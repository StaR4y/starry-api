package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.admin.AdminUserEntity;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiException;
import tech.starryapi.common.GlobalExceptionHandler;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.plugin.sdk.PluginContext.Level;

/** The plugin management API with its audit: who may call it, what each call leaves behind, and what it never does. */
class PluginAdminControllerTest {
    private static final AdminPrincipal ROOT = new AdminPrincipal("root-id", "root", "ADMIN", null, false);
    private final AdminAuth auth = mock(AdminAuth.class);
    private final PluginSecurityService security = mock(PluginSecurityService.class);
    private final PluginRuntime runtime = mock(PluginRuntime.class);
    private final PluginStore store = mock(PluginStore.class);
    private final PluginLogs logs = new PluginLogs();
    private final PluginAudit audit = PluginTestSupport.audit(store, logs);
    /** What was appended to the audit, in order, and what the work did in between. */
    private final List<Object> happened = new CopyOnWriteArrayList<>();
    private WebTestClient client;

    @BeforeEach void setup() {
        when(auth.verifyAdmin(any())).thenReturn(ROOT);
        when(security.root(any())).thenReturn(Mono.just(new AdminUserEntity()));
        when(store.append(anyList())).thenAnswer(call -> Mono.fromRunnable(() -> happened.addAll(call.getArgument(0))));
        when(runtime.requireMode()).thenReturn(Mono.empty());
        client = WebTestClient.bindToController(new PluginAdminController(auth, security, runtime, store, logs, audit))
            .controllerAdvice(new GlobalExceptionHandler()).build();
    }

    private List<PluginAuditEntry> rows() {
        audit.flush();
        return happened.stream().filter(PluginAuditEntry.class::isInstance).map(PluginAuditEntry.class::cast).toList();
    }

    private static Mono<AdminUserEntity> notRoot() {
        return Mono.error(new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "Root required"));
    }

    // ---- who may call it ----

    @Test void nobodyButRootGetsAnythingAndTheAttemptIsInTheAudit() {
        when(security.root(any())).thenReturn(notRoot());
        var executed = new AtomicBoolean();
        when(runtime.action(any(), any(), any())).thenReturn(Mono.fromRunnable(() -> executed.set(true)));
        Map<String, HttpMethod> calls = Map.of("/admin/plugins/example/actions/start", HttpMethod.POST, "/admin/plugins/developer-mode", HttpMethod.DELETE,
            "/admin/plugins/example/config", HttpMethod.GET);
        calls.forEach((uri, method) -> client.method(method).uri(uri).exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_ROOT_REQUIRED"));

        assertThat(executed).isFalse();
        verify(security, never()).disable(any());
        assertThat(rows()).hasSize(3).allSatisfy(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.DENIED);
            assertThat(row.status()).isEqualTo(403);
            assertThat(row.errorCode()).isEqualTo("PLUGIN_ROOT_REQUIRED");
            assertThat(row.actor()).isEqualTo("root-id");
        }).extracting(PluginAuditEntry::action).containsExactlyInAnyOrder(Action.START, Action.DEVELOPER_MODE_OFF, Action.READ_CONFIG);
    }

    @Test void theListDoesNotShowPluginsToAnybodyElse() {
        when(security.root(any())).thenReturn(notRoot());
        client.get().uri("/admin/plugins").exchange().expectStatus().isForbidden()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_ROOT_REQUIRED");
        verifyNoInteractions(runtime);
        assertThat(rows()).singleElement().satisfies(row -> assertThat(row.outcome()).isEqualTo(Outcome.DENIED));
    }

    /** Somebody who signed in and is no administrator is named; the plugin in the address is only what they typed. */
    @Test void aUserWhoIsNoAdministratorIsRefusedAndNamedWithoutTheirWords() {
        when(auth.verifyAdmin(any())).thenThrow(new ApiException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED", "no"));
        when(auth.verifyAllowFirstLogin(any())).thenReturn(new AdminPrincipal("user-7", "someone", "USER", null, false));
        for (int i = 0; i < 5; i++) {
            client.post().uri("/admin/plugins/made-up-" + i + "/actions/start").header("X-Forwarded-For", "203.0.113." + i)
                .exchange().expectStatus().isForbidden();
        }
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.actor()).isEqualTo("user-7");
            assertThat(row.actorName()).isEqualTo("someone");
            assertThat(row.pluginId()).isEmpty();
            assertThat(row.calls()).isEqualTo(5);
            assertThat(row.toString()).doesNotContain("made-up", "203.0.113");
        });
        verifyNoInteractions(runtime, security);
    }

    @Test void withoutASessionThereIsNobodyToNameAndNothingIsKept() {
        when(auth.verifyAdmin(any())).thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "sign in"));
        client.post().uri("/admin/plugins/example/actions/start").exchange().expectStatus().isUnauthorized();
        assertThat(rows()).isEmpty();
        verifyNoInteractions(runtime, security);
    }

    // ---- what a change leaves behind ----

    @Test void aChangeIsWrittenBeforeItRunsAndWithItsResult() {
        when(runtime.action(eq("example"), eq("start"), any())).thenAnswer(call -> Mono.fromRunnable(() -> {
            happened.add("started");
            call.<PluginApiCall>getArgument(2).note("version", "1.2.3");
        }));
        client.post().uri("/admin/plugins/example/actions/start?note=private-query").header("X-Forwarded-For", "203.0.113.7, 10.0.0.1")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store").expectBody().jsonPath("$.data").isEqualTo(true);

        assertThat(happened).hasSize(3);
        assertThat(happened.get(1)).isEqualTo("started");
        var requested = (PluginAuditEntry) happened.get(0);
        var result = (PluginAuditEntry) happened.get(2);
        assertThat(requested.outcome()).isEqualTo(Outcome.REQUESTED);
        assertThat(requested.status()).isNull();
        assertThat(result.outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.callId()).isEqualTo(requested.callId()).hasSize(36);
        assertThat(result.operation()).isEqualTo("POST /admin/plugins/{id}/actions/{action}");
        assertThat(result.pluginId()).isEqualTo("example");
        assertThat(result.detail()).isEqualTo("version=1.2.3");
        assertThat(result.clientAddress()).startsWith("203.0.113.7");
        assertThat(happened.toString()).doesNotContain("private-query");
    }

    @Test void aFailureIsWrittenWithWhatTheCallerWasTold() {
        when(runtime.action(any(), any(), any())).thenReturn(Mono.error(new ApiException(HttpStatus.CONFLICT, "PLUGIN_RESTART_REQUIRED", "restart")));
        client.post().uri("/admin/plugins/example/actions/reload").exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_RESTART_REQUIRED");
        assertThat(rows()).last().satisfies(row -> {
            assertThat(row.action()).isEqualTo(Action.RELOAD);
            assertThat(row.outcome()).isEqualTo(Outcome.FAILED);
            assertThat(row.status()).isEqualTo(409);
            assertThat(row.errorCode()).isEqualTo("PLUGIN_RESTART_REQUIRED");
        });
    }

    /** Without the line there would be a change nobody can account for. */
    @Test void aChangeThatCanNotBeWrittenDownDoesNotHappen() {
        when(store.append(anyList())).thenReturn(Mono.error(new IllegalStateException("private-database-message")));
        var executed = new AtomicBoolean();
        when(runtime.action(any(), any(), any())).thenReturn(Mono.fromRunnable(() -> executed.set(true)));
        client.post().uri("/admin/plugins/example/actions/stop").exchange().expectStatus().isEqualTo(503)
            .expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_AUDIT_UNAVAILABLE");
        assertThat(executed).isFalse();
        assertThat(logs.list("", 0)).extracting(PluginDtos.Log::event).containsExactly("AUDIT_WRITE_FAILED");
        assertThat(logs.list("", 0).toString()).doesNotContain("private-database-message");
    }

    @Test void anActionThatDoesNotExistIsRefusedByTheRuntimeAndStillALine() {
        when(runtime.action(any(), any(), any())).thenReturn(Mono.error(new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PLUGIN_ACTION", "no")));
        client.post().uri("/admin/plugins/example/actions/explode").exchange().expectStatus().isBadRequest();
        assertThat(rows()).extracting(PluginAuditEntry::action).containsOnly(Action.UNKNOWN);
        assertThat(rows().getLast().errorCode()).isEqualTo("INVALID_PLUGIN_ACTION");
    }

    @Test void aBodyThatIsNotValidIsRefusedWithoutReachingTheServiceAndItsWordsStayOut() {
        client.post().uri("/admin/plugins/developer-mode").header("Content-Type", "application/json")
            .bodyValue("""
                {"password":"private-password","challengeId":"challenge","code":"12345","acceptRisk":true}
                """).exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.error.code").isEqualTo("VALIDATION_ERROR");
        client.put().uri("/admin/plugins/example/config").header("Content-Type", "application/json").bodyValue("{\"json\":\"private-config")
            .exchange().expectStatus().isBadRequest();
        verify(security, never()).enable(any(), any(), any(), any());
        verify(runtime, never()).configure(any(), any());
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.FAILED).extracting(PluginAuditEntry::status).containsExactly(400, 400);
        assertThat(rows().toString() + logs.list("", 0)).doesNotContain("private-");
    }

    @Test void aConfigurationIsNotInTheAuditAndNeitherIsWhatIsSentToAPlugin() {
        when(runtime.configure("example", "{\"key\":\"private-value\"}")).thenReturn(Mono.just(List.of("key")));
        when(runtime.debug(eq("example"), any())).thenReturn(Mono.just(new PluginDtos.DebugResult("{\"a\":\"private-answer\"}", 3)));
        client.put().uri("/admin/plugins/example/config").header("Content-Type", "application/json")
            .bodyValue(Map.of("json", "{\"key\":\"private-value\"}")).exchange().expectStatus().isOk();
        client.post().uri("/admin/plugins/example/debug").header("Content-Type", "application/json")
            .bodyValue(Map.of("command", "health", "json", "{\"in\":\"private-input\"}")).exchange().expectStatus().isOk();
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.SUCCEEDED).extracting(PluginAuditEntry::action, PluginAuditEntry::detail)
            .containsExactly(tuple(Action.CONFIGURE, "changed=key"), tuple(Action.DEBUG, "command=health"));
        assertThat(rows().toString()).doesNotContain("private-");
    }

    @Test void anUploadNamesItsPluginOnceThatIsKnown() {
        when(runtime.install(any(), any())).thenAnswer(call -> Mono.fromRunnable(() -> call.<PluginApiCall>getArgument(1).plugin("example")));
        client.post().uri("/admin/plugins").body(upload()).exchange().expectStatus().isOk();
        assertThat(rows()).extracting(PluginAuditEntry::pluginId).containsExactly("", "example");
        assertThat(rows()).extracting(PluginAuditEntry::action).containsOnly(Action.INSTALL);
    }

    @Test void nothingIsUploadedWhileDeveloperModeIsOff() {
        when(runtime.requireMode()).thenReturn(Mono.error(new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_DEVELOPER_MODE_DISABLED", "off")));
        client.post().uri("/admin/plugins").body(upload()).exchange().expectStatus().isForbidden();
        verify(runtime, never()).install(any(), any());
        assertThat(rows()).last().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.DENIED);
            assertThat(row.errorCode()).isEqualTo("PLUGIN_DEVELOPER_MODE_DISABLED");
        });
    }

    private static BodyInserters.MultipartInserter upload() {
        var parts = new MultipartBodyBuilder();
        parts.part("file", new byte[] {1, 2, 3}).filename("plugin.jar");
        return BodyInserters.fromMultipartData(parts.build());
    }

    @Test void theModeIsOffAlsoWhenAPluginThenDoesNotStop() {
        when(security.disable(ROOT)).thenReturn(Mono.empty());
        when(runtime.stopAll()).thenReturn(Mono.error(new ApiException(HttpStatus.CONFLICT, "PLUGIN_OPERATION_FAILED", "stop failed")));
        client.delete().uri("/admin/plugins/developer-mode").exchange().expectStatus().isEqualTo(409);
        assertThat(rows()).last().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.FAILED);
            assertThat(row.detail()).contains("developer_mode=off");
        });
        var order = inOrder(security, runtime);
        order.verify(security).disable(ROOT);
        order.verify(runtime).stopAll();
    }

    @Test void whichPluginsWentOnWhenTheModeWasTurnedOffIsInTheAudit() {
        when(security.disable(ROOT)).thenReturn(Mono.empty());
        when(runtime.stopAll()).thenReturn(Mono.just(List.of("one", "two")));
        client.delete().uri("/admin/plugins/developer-mode").exchange().expectStatus().isOk();
        assertThat(rows()).last().extracting(PluginAuditEntry::outcome, PluginAuditEntry::detail)
            .containsExactly(Outcome.SUCCEEDED, "developer_mode=off not_stopped=one,two");

        when(runtime.stopAll()).thenReturn(Mono.just(List.of()));
        client.delete().uri("/admin/plugins/developer-mode").exchange().expectStatus().isOk();
        assertThat(rows().getLast().detail()).isEqualTo("developer_mode=off");
    }

    // ---- a plugin that calls it as Root ----

    @Test void aPluginThatUsesItsSessionIsNamedAndNotRoot() {
        when(auth.presentedToken(any())).thenReturn("adm-plugin-session");
        audit.sessionOpened("adm-plugin-session", "ops-sentinel");
        when(runtime.action(any(), any(), any())).thenReturn(Mono.empty());
        client.post().uri("/admin/plugins/example/actions/stop").exchange().expectStatus().isOk();
        assertThat(rows()).allSatisfy(row -> {
            assertThat(row.actor()).isEqualTo("plugin:ops-sentinel");
            assertThat(row.actorName()).isEqualTo("ops-sentinel");
        });
        audit.sessionClosed("adm-plugin-session");
        happened.clear();
        client.post().uri("/admin/plugins/example/actions/stop").exchange().expectStatus().isOk();
        assertThat(rows()).allSatisfy(row -> assertThat(row.actor()).isEqualTo("root-id"));
        assertThat(rows().toString()).doesNotContain("adm-plugin-session");
    }

    // ---- reading ----

    @Test void readingAConfigurationIsALineEachTimeAndWithoutItThereIsNoAnswer() {
        when(runtime.configuration("example")).thenReturn(Mono.just("{\"key\":\"private-value\"}"));
        client.get().uri("/admin/plugins/example/config").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.data").isEqualTo("{\"key\":\"private-value\"}");
        client.get().uri("/admin/plugins/example/config").exchange().expectStatus().isOk();
        assertThat(rows()).hasSize(2).allSatisfy(row -> {
            assertThat(row.action()).isEqualTo(Action.READ_CONFIG);
            assertThat(row.outcome()).isEqualTo(Outcome.SUCCEEDED);
            assertThat(row.toString()).doesNotContain("private-value");
        });
        when(store.append(anyList())).thenReturn(Mono.error(new IllegalStateException()));
        client.get().uri("/admin/plugins/example/config").exchange().expectStatus().isEqualTo(503)
            .expectBody().jsonPath("$.data").doesNotExist();
    }

    @Test void whatThePagePollsLeavesNoLineWhenItSucceeds() {
        when(store.security()).thenReturn(Mono.just(new PluginStore.SecurityState(true, null, null, null, null, null, null, null, false, 0, null)));
        when(runtime.list()).thenReturn(Mono.just(List.of()));
        when(runtime.restartReasons()).thenReturn(List.of());
        when(store.audits(any())).thenReturn(Flux.empty());
        when(store.usage(any())).thenReturn(Mono.just(new PluginDtos.AuditSummary(Instant.EPOCH, new PluginDtos.ApiUsage(0, 0, 0),
            new PluginDtos.ApiUsage(0, 0, 0), List.of())));
        for (String uri : new String[] {"/admin/plugins", "/admin/plugins/logs", "/admin/plugins/audit", "/admin/plugins/audit/summary"}) {
            client.get().uri(uri).exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");
        }
        assertThat(rows()).isEmpty();
    }

    @Test void rootReceivesTheVersionsAndConcreteRestartDiagnostics() {
        var user = new AdminUserEntity(); user.setEmail("root@example.test");
        when(security.root(any())).thenReturn(Mono.just(user));
        when(store.security()).thenReturn(Mono.just(new PluginStore.SecurityState(true, null, null, null,
            null, null, null, null, false, 0, null)));
        when(runtime.list()).thenReturn(Mono.just(List.of()));
        when(runtime.restartRequired()).thenReturn(true);
        when(runtime.restartReasons()).thenReturn(List.of(new PluginDtos.RestartReason("example-plugin", "STOP",
            "STOP_FAILED", "Stop callback failed", Instant.now())));
        client.get().uri("/admin/plugins").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.data.apiVersion").isEqualTo("1")
            .jsonPath("$.data.sdkVersion").isEqualTo("1.2")
            .jsonPath("$.data.rootEmail").isEqualTo("r***@example.test")
            .jsonPath("$.data.restartRequired").isEqualTo(true)
            .jsonPath("$.data.restartReasons[0].pluginId").isEqualTo("example-plugin")
            .jsonPath("$.data.restartReasons[0].code").isEqualTo("STOP_FAILED");
    }

    @Test void theAuditIsFilteredAsAskedWithinLimits() {
        when(store.audits(any())).thenReturn(Flux.empty());
        client.get().uri(uri -> uri.path("/admin/plugins/audit").queryParam("plugin", " example ").queryParam("before", "-5")
            .queryParam("source", "plugin").queryParam("outcome", "denied, failed,,timeout").queryParam("q", " 50% ")
            .queryParam("limit", "9999").build()).exchange().expectStatus().isOk();
        client.get().uri("/admin/plugins/audit").exchange().expectStatus().isOk();
        var query = ArgumentCaptor.forClass(PluginStore.AuditQuery.class);
        verify(store, times(2)).audits(query.capture());
        assertThat(query.getAllValues()).containsExactly(new PluginStore.AuditQuery("example", 0, "PLUGIN", "DENIED,FAILED,TIMEOUT", "50%", "", 200),
            new PluginStore.AuditQuery("", 0, "", "", "", "", 100));
    }

    /** What a reader types is looked for in the rows, and what the page calls by another name comes as codes beside it. */
    @Test void theNamesThePageGivesToActionsAndEventsAreFoundByTheirCodes() {
        when(store.audits(any())).thenReturn(Flux.empty());
        client.get().uri(uri -> uri.path("/admin/plugins/audit").queryParam("q", "启动").queryParam("action", "start, reload,,START").build())
            .exchange().expectStatus().isOk();
        var query = ArgumentCaptor.forClass(PluginStore.AuditQuery.class);
        verify(store).audits(query.capture());
        assertThat(query.getValue()).isEqualTo(new PluginStore.AuditQuery("", 0, "", "", "启动", "START,RELOAD", 100));

        logs.host("one", Level.WARN, "STOP_FAILED", "", Map.of());
        logs.host("one", Level.INFO, "STARTED", "", Map.of("note", "failed before"));
        logs.host("one", Level.INFO, "INSTALLED", "", Map.of());
        client.get().uri("/admin/plugins/logs?q=FAILED before&event=stop_failed").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.data.length()").isEqualTo(2).jsonPath("$.data[0].event").isEqualTo("STOP_FAILED").jsonPath("$.data[1].event").isEqualTo("STARTED");
        client.get().uri("/admin/plugins/logs?event=installed").exchange().expectStatus().isOk().expectBody().jsonPath("$.data.length()").isEqualTo(1);

        logs.api("one", Level.WARN, "EGRESS", Map.of("outcome", "TIMEOUT"), null);
        client.get().uri("/admin/plugins/logs?q=nowhere&outcome=timeout,denied").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.data[0].event").isEqualTo("EGRESS");
    }

    @Test void theLogIsReadOnFromAnEntryAndBackFromOne() {
        for (int i = 0; i < 6; i++) logs.host("one", Level.INFO, "STEP_" + i, "", Map.of());
        List<Long> sequences = logs.list("one", 0).stream().map(PluginDtos.Log::sequence).toList();
        java.util.function.Function<String, WebTestClient.BodyContentSpec> read = query -> client.get().uri("/admin/plugins/logs?limit=2" + query).exchange()
            .expectStatus().isOk().expectBody().jsonPath("$.data.length()").isEqualTo(2);
        read.apply("").jsonPath("$.data[0].event").isEqualTo("STEP_4").jsonPath("$.data[1].event").isEqualTo("STEP_5");
        read.apply("&after=" + sequences.get(1)).jsonPath("$.data[0].event").isEqualTo("STEP_2").jsonPath("$.data[1].event").isEqualTo("STEP_3");
        read.apply("&before=" + sequences.get(4)).jsonPath("$.data[0].event").isEqualTo("STEP_2").jsonPath("$.data[1].event").isEqualTo("STEP_3");
        read.apply("&before=-7&after=-7").jsonPath("$.data[0].event").isEqualTo("STEP_4");
    }

    /** A filter that means nothing would otherwise look like an audit in which nothing happened. */
    @Test void aFilterThatDoesNotExistIsRefusedAndNotAnEmptyList() {
        String many = String.join(",", java.util.Collections.nCopies(101, "x")).replace("x", "A") + "," + java.util.stream.IntStream.range(0, 101)
            .mapToObj(i -> "A" + i).collect(java.util.stream.Collectors.joining(","));
        for (String wrong : new String[] {"/audit?source=nobody", "/audit?source=plugin,management", "/audit?outcome=denied,refused",
            "/audit?action=a-b", "/audit?action=" + many, "/logs?event=a b", "/logs?event=" + "A".repeat(65), "/logs?outcome=late"}) {
            client.get().uri("/admin/plugins" + wrong).exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.error.code").isEqualTo("INVALID_FILTER");
        }
        verify(store, never()).audits(any());
        assertThat(rows()).as("the page's own question, and nothing that happened to a plugin").isEmpty();

        when(security.root(any())).thenReturn(notRoot());
        client.get().uri("/admin/plugins/audit?source=nobody").exchange().expectStatus().isForbidden();
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "24, 24", "0, 1", "-3, 1", "999999, 2160"})
    void theSummaryLooksBackSoManyHours(int asked, int hours) {
        when(store.usage(any())).thenReturn(Mono.just(new PluginDtos.AuditSummary(Instant.EPOCH, new PluginDtos.ApiUsage(3, 1, 1),
            new PluginDtos.ApiUsage(20, 0, 2), List.of(new PluginDtos.PluginUsage("example", 20, 0, 2)))));
        client.get().uri("/admin/plugins/audit/summary?hours=" + asked).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.data.management.calls").isEqualTo(3).jsonPath("$.data.plugin.failed").isEqualTo(2)
            .jsonPath("$.data.plugins[0].pluginId").isEqualTo("example");
        var since = ArgumentCaptor.forClass(Instant.class);
        verify(store).usage(since.capture());
        assertThat(since.getValue()).isCloseTo(Instant.now().minus(Duration.ofHours(hours)), within(20, java.time.temporal.ChronoUnit.SECONDS));
    }

    @Test void theLogIsFilteredAsAsked() {
        logs.add("one", Level.DEBUG, "a detail");
        logs.host("one", Level.WARN, "STOP_FAILED", "", Map.of("operation", "STOP"));
        logs.add("two", Level.ERROR, "another");
        Supplier<WebTestClient.BodyContentSpec> warnings = () -> client.get().uri("/admin/plugins/logs?plugin=one&level=warn").exchange()
            .expectStatus().isOk().expectBody();
        warnings.get().jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.data[0].event").isEqualTo("STOP_FAILED")
            .jsonPath("$.data[0].source").isEqualTo("HOST").jsonPath("$.data[0].fields.operation").isEqualTo("STOP");
        client.get().uri("/admin/plugins/logs?source=plugin&q=ANOTHER").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.data[0].pluginId").isEqualTo("two");
        client.get().uri("/admin/plugins/logs?limit=1").exchange().expectStatus().isOk().expectBody().jsonPath("$.data.length()").isEqualTo(1);
        for (String wrong : new String[] {"level=loud", "source=nobody"}) {
            client.get().uri("/admin/plugins/logs?" + wrong).exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.error.code").isEqualTo("INVALID_FILTER");
        }
    }

    @Test void requestObjectsNeverRenderSecrets() {
        assertThat(new PluginDtos.Enable("secret", "challenge", "123456", true, "1.0", "zh-CN", "a".repeat(64)).toString()).doesNotContain("secret", "123456");
        assertThat(new PluginDtos.Configure("secret-config").toString()).doesNotContain("secret-config");
        assertThat(new PluginDtos.Debug("health", "secret-input").toString()).doesNotContain("secret-input");
    }
}
