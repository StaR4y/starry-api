package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tech.starryapi.plugin.PluginTestSupport.*;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import tech.starryapi.admin.*;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRegistry;

class PluginHostContextTest {
    private final PluginLogs logs = new PluginLogs();
    private final PluginStore auditStore = mock(PluginStore.class);
    private final List<PluginAuditEntry> rows = collectRows(auditStore);
    private final PluginAudit audit = audit(auditStore, logs);
    private PluginApiRoutes routes = routes();

    /** What the audit says about the calls so far. */
    private List<PluginAuditEntry> rows() {
        audit.flush();
        return rows;
    }

    @Test void delegatesLocalApiAndRevokesTemporarySession() {
        AtomicReference<String> authorization = new AtomicReference<>();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            authorization.set(request.requestHeaders().get("Authorization"));
            return response.sendString(Mono.just("{\"ok\":true}"));
        }).bindNow();
        try {
            var host = mock(ApplicationContext.class);
            var users = mock(AdminUserRepository.class);
            var sessions = new AdminSessionService(new ProxyProperties());
            var root = new AdminUserEntity(); root.setUserId("root"); root.setUsername("admin");
            root.setEnabled(true); root.setRole("ADMIN"); root.setFirstLogin(false);
            when(host.getBean(AdminUserRepository.class)).thenReturn(users);
            when(host.getBean(AdminSessionService.class)).thenReturn(sessions);
            when(users.findApplicationRoot()).thenReturn(Mono.just(root));
            var context = context(host, true, server.port());
            var result = context.request("GET", "/status?token=private-query", Map.of("X-Note", "private-header"), "private-body".getBytes()).block();
            assertThat(result.status()).isEqualTo(200);
            assertThat(new String(result.body(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("{\"ok\":true}");
            assertThat(authorization.get()).startsWith("Bearer adm-");
            assertThatThrownBy(() -> sessions.verify(authorization.get().substring(7))).isInstanceOf(ApiException.class);
            assertThat(rows()).singleElement().satisfies(row -> {
                assertThat(row.source()).isEqualTo(PluginAuditEntry.Source.PLUGIN);
                assertThat(row.actor()).isEqualTo("plugin:test-plugin");
                assertThat(row.action()).isEqualTo(PluginAuditEntry.Action.HTTP_REQUEST);
                assertThat(row.target()).isEqualTo("/status");
                assertThat(row.outcome()).isEqualTo(PluginAuditEntry.Outcome.SUCCEEDED);
                assertThat(row.status()).isEqualTo(200);
            });
            assertThat(rows().toString() + logs.list("", 0)).doesNotContain("private-", authorization.get().substring(7));
        } finally { server.disposeNow(); }
    }

    /** While the request runs, the service knows whose session it is; its own API then names the plugin and not Root. */
    @Test void theSessionOfARequestIsKnownAsThePluginsWhileItRuns() {
        var during = new java.util.concurrent.atomic.AtomicReference<String>();
        var token = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            token.set(request.requestHeaders().get("Authorization").substring(7));
            during.set(audit.pluginOf(token.get()));
            return response.status(request.uri().startsWith("/no") ? 403 : 500).send();
        }).bindNow();
        try {
            var context = context(hostWithRoot(), true, server.port());
            assertThat(context.request("POST", "/no", Map.of(), null).block().status()).as("the plugin sees the answer as it is").isEqualTo(403);
            assertThat(context.request("GET", "/broken", Map.of(), null).block().status()).isEqualTo(500);
            assertThat(during.get()).isEqualTo("test-plugin");
            assertThat(audit.pluginOf(token.get())).isNull();
            assertThat(rows()).extracting(PluginAuditEntry::target, PluginAuditEntry::outcome, PluginAuditEntry::status).containsExactly(
                tuple("/no", PluginAuditEntry.Outcome.DENIED, 403), tuple("/broken", PluginAuditEntry.Outcome.FAILED, 500));
            assertThat(logs.list("test-plugin", 0)).extracting(PluginDtos.Log::level).containsExactly("WARN", "WARN");
        } finally { server.disposeNow(); }
    }

    /** Every way a plugin can be refused is a line, and says why. */
    @Test void aRefusedRequestIsALineWithItsReason() {
        var context = context(hostWithRoot(), true, 1);
        for (String uri : new String[] {"https://example.test/x?private-query", "relative", "/%zz"}) {
            assertThatThrownBy(() -> context.request("GET", uri, Map.of(), null).block()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> context(hostWithRoot(), false, 1).request("GET", "/off", Map.of(), null).block()).isInstanceOf(IllegalStateException.class);
        var noRoot = mock(ApplicationContext.class);
        var users = mock(AdminUserRepository.class);
        when(noRoot.getBean(AdminUserRepository.class)).thenReturn(users);
        when(users.findApplicationRoot()).thenReturn(Mono.empty());
        assertThatThrownBy(() -> context(noRoot, true, 1).request("GET", "/no-root", Map.of(), null).block()).isInstanceOf(IllegalStateException.class);
        context.revoke();
        assertThatThrownBy(() -> context.requestStream("GET", "/late", Map.of(), null).blockLast()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> context.service(String.class)).isInstanceOf(IllegalStateException.class);

        assertThat(rows()).allSatisfy(row -> assertThat(row.outcome()).isEqualTo(PluginAuditEntry.Outcome.DENIED))
            .extracting(PluginAuditEntry::target, PluginAuditEntry::errorCode).containsExactly(
            tuple("https://example.test/x", "INVALID_REQUEST"), tuple("relative", "INVALID_REQUEST"), tuple("/%zz", "INVALID_REQUEST"), tuple("/off", "DEVELOPER_MODE_DISABLED"),
            tuple("/no-root", "ROOT_UNAVAILABLE"), tuple("/late", "PLUGIN_REVOKED"), tuple("java.lang.String", "PLUGIN_REVOKED"));
        assertThat(rows().toString()).doesNotContain("private-query");
    }

    @Test void whatAPluginLooksUpIsALineAndAServiceThatIsNotThereIsAFailure() {
        var host = mock(ApplicationContext.class);
        when(host.getBean(String.class)).thenReturn("one");
        when(host.getBean(Integer.class)).thenThrow(new org.springframework.beans.factory.NoSuchBeanDefinitionException(Integer.class));
        var context = context(host, true, 1);
        context.service(String.class);
        context.service(String.class);
        assertThatThrownBy(() -> context.service(Integer.class)).isInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class);
        assertThat(rows()).extracting(PluginAuditEntry::operation, PluginAuditEntry::target, PluginAuditEntry::outcome, PluginAuditEntry::calls, PluginAuditEntry::errorCode)
            .containsExactly(tuple("PluginContext.service", "java.lang.String", PluginAuditEntry.Outcome.SUCCEEDED, 2L, ""),
                tuple("PluginContext.service", "java.lang.Integer", PluginAuditEntry.Outcome.FAILED, 1L, "NoSuchBeanDefinitionException"));
    }

    // ---- prompt injection and egress as a plugin gets them ----

    @Test void theOtherTablesThatGoByAPluginsIdAreViewsToo() {
        var hub = new tech.starryapi.proxy.PromptInjectionHub();
        tech.starryapi.proxy.PluginEgress egress = request -> Flux.just(new tech.starryapi.proxy.PluginWireEvent.Head(204, Map.of()));
        var host = mock(ApplicationContext.class);
        when(host.getBean(tech.starryapi.proxy.PromptInjectionRegistry.class)).thenReturn(hub);
        when(host.getBean(tech.starryapi.proxy.PromptInjectionHub.class)).thenReturn(hub);
        when(host.getBean(tech.starryapi.proxy.PluginEgress.class)).thenReturn(egress);
        when(host.getBeansOfType(Object.class)).thenReturn(Map.of("hub", hub, "egress", egress));
        var context = context(host, true, 1);
        var registry = context.service(tech.starryapi.proxy.PromptInjectionRegistry.class);
        assertThat(registry).isNotSameAs(hub);
        assertThatThrownBy(() -> context.service(tech.starryapi.proxy.PromptInjectionHub.class)).isInstanceOf(IllegalArgumentException.class);
        assertThat(context.services(Object.class).values()).doesNotContain(hub, egress).contains(registry);

        assertThat(context.provides()).isEmpty();
        registry.register(target -> List.of());
        assertThat(context.provides()).containsExactly("PROMPT_INJECTION");
        context.service(tech.starryapi.proxy.PluginEgress.class).exchange(new tech.starryapi.proxy.PluginEgressRequest(null, null, "GET",
            URI.create("https://a.test/private-path"), null, null)).blockLast();
        assertThat(rows()).extracting(PluginAuditEntry::action).contains(PluginAuditEntry.Action.REGISTER_INJECTION, PluginAuditEntry.Action.EGRESS);
        assertThat(rows().toString()).doesNotContain("private-path");

        context.revoke();
        assertThatThrownBy(() -> context.service(tech.starryapi.proxy.PluginEgress.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.register(target -> List.of())).isInstanceOf(IllegalStateException.class);
    }

    /** What a plugin that is being taken down still has in flight ends, and the host waits for it before the classes go. */
    @Test void egressInFlightCountsAsARunningRequestAndEndsWithTheContext() throws Exception {
        var cancelled = new java.util.concurrent.CountDownLatch(1);
        var host = mock(ApplicationContext.class);
        when(host.getBean(tech.starryapi.proxy.PluginEgress.class)).thenReturn(request -> Flux.<tech.starryapi.proxy.PluginWireEvent>never().doOnCancel(cancelled::countDown));
        var context = context(host, true, 1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var ended = new java.util.concurrent.CountDownLatch(1);
        context.service(tech.starryapi.proxy.PluginEgress.class).exchange(new tech.starryapi.proxy.PluginEgressRequest(null, null, "GET", URI.create("https://a.test/"), null, null))
            .subscribe(event -> {}, error -> { failure.set(error); ended.countDown(); });
        var report = context.cleanup(java.time.Duration.ofSeconds(3));
        assertThat(cancelled.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(ended.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(report.complete()).isTrue();
        assertThat(rows()).filteredOn(row -> row.action() == PluginAuditEntry.Action.EGRESS).singleElement()
            .satisfies(row -> assertThat(row.outcome()).isEqualTo(PluginAuditEntry.Outcome.CANCELLED));
    }

    /** Its stop callback has a token to bring home, or a session to end: that goes out after the plugin has lost everything else. */
    @Test void whatAPluginSendsOutsideOutlivesTheRestOfItsContextUntilTheHostEndsIt() {
        for (boolean cut : new boolean[] {false, true}) {
            var sent = new java.util.concurrent.atomic.AtomicInteger();
            var host = mock(ApplicationContext.class);
            when(host.getBean(tech.starryapi.proxy.PluginEgress.class)).thenReturn(request -> Flux.defer(() -> {
                sent.incrementAndGet();
                return Flux.just(new tech.starryapi.proxy.PluginWireEvent.Head(204, Map.of()));
            }));
            var context = context(host, true, 1);
            var egress = context.service(tech.starryapi.proxy.PluginEgress.class);
            var request = new tech.starryapi.proxy.PluginEgressRequest(null, null, "POST", URI.create("https://a.test/token"), null, null);
            context.deactivate();
            assertThatThrownBy(context::configJson).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> context.service(tech.starryapi.proxy.PluginEgress.class)).isInstanceOf(IllegalStateException.class);
            egress.exchange(request).blockLast();
            assertThat(sent).hasValue(1);
            if (cut) context.cutOff(); else context.revoke();
            assertThatThrownBy(() -> egress.exchange(request).blockLast()).isInstanceOf(IllegalStateException.class);
            assertThat(sent).as("nothing goes out any more").hasValue(1);
        }
    }

    /** A plugin that can not be stopped still holds what it opened: closing that under its hands is not the host's to do. */
    @Test void cuttingAPluginOffLeavesItsResources() {
        var context = context(mock(ApplicationContext.class), true, 1);
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        context.manage(closed::incrementAndGet);
        context.cutOff();
        assertThat(closed).hasValue(0);
        context.revoke();
        assertThat(closed).hasValue(1);
    }

    @Test void aPluginWritesAStructuredEntry() {
        var context = context(mock(ApplicationContext.class), true, 1);
        context.log(tech.starryapi.plugin.sdk.PluginContext.Level.WARN, "sync slow", "the sync takes long", Map.of("seconds", 42));
        context.log(tech.starryapi.plugin.sdk.PluginContext.Level.ERROR, "SYNC_FAILED", "the sync failed", new IllegalStateException("private-value"));
        context.log(null, "SYNC_DONE all of it");
        assertThat(logs.list("test-plugin", 0)).extracting(PluginDtos.Log::level, PluginDtos.Log::event, PluginDtos.Log::message, PluginDtos.Log::source).containsExactly(
            tuple("WARN", "SYNC_SLOW", "the sync takes long", "PLUGIN"), tuple("ERROR", "SYNC_FAILED", "the sync failed", "PLUGIN"), tuple("INFO", "SYNC_DONE", "all of it", "PLUGIN"));
        assertThat(logs.list("test-plugin", 0).get(1).error().type()).isEqualTo("java.lang.IllegalStateException");
        assertThat(logs.list("", 0).toString()).doesNotContain("private-value");
    }

    private static ApplicationContext hostWithRoot() {
        var host = mock(ApplicationContext.class);
        var users = mock(AdminUserRepository.class);
        var root = new AdminUserEntity(); root.setUserId("root"); root.setUsername("admin");
        root.setEnabled(true); root.setRole("ADMIN"); root.setFirstLogin(false);
        when(host.getBean(AdminUserRepository.class)).thenReturn(users);
        when(host.getBean(AdminSessionService.class)).thenReturn(new AdminSessionService(new ProxyProperties()));
        when(users.findApplicationRoot()).thenReturn(Mono.just(root));
        return host;
    }

    @Test void rejectsExternalAndProtocolRelativeUris() throws Exception {
        var context = context(mock(ApplicationContext.class), true, 1);
        for (String uri : new String[] {"https://example.test/", "//example.test/", "/\\example.test/"}) {
            assertThatThrownBy(() -> context.request("GET", uri, Map.of(), null).block()).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> context.requestStream("GET", uri, Map.of(), null).blockLast()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(context.cleanup(java.time.Duration.ofSeconds(1)).complete()).isTrue();
    }

    @Test void disabledModeOrRevokedContextCannotInvokeApi() {
        var host = mock(ApplicationContext.class);
        var disabled = context(host, false, 1);
        assertThatThrownBy(() -> disabled.request("GET", "/status", Map.of(), null).block()).isInstanceOf(IllegalStateException.class);
        var revoked = context(host, true, 1); revoked.revoke();
        assertThatThrownBy(() -> revoked.service(String.class)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(host);
    }

    @Test void publicServicesAreAvailableWithoutDomainAllowlist() {
        var host = mock(ApplicationContext.class); when(host.getBean(String.class)).thenReturn("example service");
        assertThat(context(host, true, 1).service(String.class)).isEqualTo("example service");
    }

    @Test void discoversNamedServicesAndExposesAnImmutableSnapshot() {
        var host = mock(ApplicationContext.class);
        when(host.getBean("first", String.class)).thenReturn("one");
        when(host.getBeansOfType(String.class)).thenReturn(Map.of("first", "one", "second", "two"));
        var context = context(host, true, 1);
        assertThat(context.service("first", String.class)).isEqualTo("one");
        var services = context.services(String.class);
        assertThat(services).containsEntry("second", "two");
        assertThatThrownBy(() -> services.put("third", "three")).isInstanceOf(UnsupportedOperationException.class);
        context.revoke();
        assertThatThrownBy(() -> context.services(String.class)).isInstanceOf(IllegalStateException.class);
    }

    @Test void advertisesCapabilitiesAndRevokesRetainedHelpers() {
        var context = context(mock(ApplicationContext.class), true, 1);
        assertThat(context.sdkVersion()).isEqualTo("1.2");
        assertThat(context.capabilities()).contains("http-stream", "managed-tasks", "json", "structured-log");
        assertThat(context.config(Map.class)).isEmpty();
        var json = context.json();
        var tasks = context.tasks();
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        context.manage(() -> closed.set(true));
        context.revoke();
        assertThat(closed).isTrue();
        assertThatThrownBy(() -> json.write(Map.of())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tasks.schedule("late", java.time.Duration.ZERO, () -> {})).isInstanceOf(IllegalStateException.class);
    }

    @Test void synchronousRequestConstructionFailureRevokesTemporarySession() {
        var host = mock(ApplicationContext.class);
        var users = mock(AdminUserRepository.class);
        var sessions = spy(new AdminSessionService(new ProxyProperties()));
        var root = new AdminUserEntity(); root.setUserId("root"); root.setUsername("admin");
        root.setEnabled(true); root.setRole("ADMIN"); root.setFirstLogin(false);
        when(host.getBean(AdminUserRepository.class)).thenReturn(users);
        when(host.getBean(AdminSessionService.class)).thenReturn(sessions);
        when(users.findApplicationRoot()).thenReturn(Mono.just(root));
        assertThatThrownBy(() -> context(host, true, 1).request(null, "/status", Map.of(), null).block())
            .isInstanceOf(NullPointerException.class);
        var token = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(sessions).invalidateSession(token.capture());
        assertThatThrownBy(() -> sessions.verify(token.getValue())).isInstanceOf(ApiException.class);
    }

    // ---- the table of upstreams as a plugin gets it: bound to its own id ----

    /** A new upstream every time: a lambda that captures nothing would be one and the same object, and a view tells upstreams apart by identity. */
    private static PluginUpstream anUpstream() {
        return new PluginUpstream() {
            @Override public Flux<tech.starryapi.proxy.PluginWireEvent> handle(tech.starryapi.proxy.PluginUpstreamRequest request) { return Flux.empty(); }
        };
    }

    /** A host that has the one table of upstreams under every name a plugin could look it up by. */
    private static ApplicationContext hostWith(PluginUpstreamHub hub) {
        var host = mock(ApplicationContext.class);
        when(host.getBean(PluginUpstreamRegistry.class)).thenReturn(hub);
        when(host.getBean(PluginUpstreamHub.class)).thenReturn(hub);
        when(host.getBean("hub", PluginUpstreamRegistry.class)).thenReturn(hub);
        when(host.getBean("hub", PluginUpstreamHub.class)).thenReturn(hub);
        when(host.getBean("hub", Object.class)).thenReturn(hub);
        when(host.getBeansOfType(PluginUpstreamRegistry.class)).thenReturn(Map.of("hub", hub));
        when(host.getBeansOfType(PluginUpstreamHub.class)).thenReturn(Map.of("hub", hub));
        when(host.getBeansOfType(Object.class)).thenReturn(Map.of("hub", hub, "text", "plain bean"));
        return host;
    }

    @Test void aPluginRegistersUnderItsOwnIdWhateverCaseItWritesItInAndUnderNoOther() {
        var hub = new PluginUpstreamHub();
        var registry = context(hostWith(hub), true, 1).service(PluginUpstreamRegistry.class);
        assertThat(registry).as("a view of the table, not the table").isNotSameAs(hub);

        var mine = anUpstream();
        registry.register("TEST-Plugin", "Test", "test-", mine);

        assertThat(hub.byOwner("test-plugin").orElseThrow().owner()).as("filed under the id it was installed with").isEqualTo("test-plugin");
        assertThat(hub.byOwner("test-plugin").orElseThrow().upstream()).isSameAs(mine);
        assertThat(hub.vendorByModelPrefix("test-model")).as("the prefix goes through").contains("Test");
        assertThat(rows().getLast()).as("the audit names the prefix it takes").satisfies(row -> {
            assertThat(row.action()).isEqualTo(PluginAuditEntry.Action.REGISTER_UPSTREAM);
            assertThat(row.target()).isEqualTo("Test");
            assertThat(row.detail()).isEqualTo("model_prefix=test-");
        });
        assertThat(logs.list("test-plugin", 0).getLast().fields()).containsEntry("target", "Test").containsEntry("model_prefix", "test-");
        for (String foreign : new String[] {"other-plugin", "", "  ", null, "test-plugin-2", "test"}) {
            assertThatThrownBy(() -> registry.register(foreign, "Other", anUpstream())).as("owner %s", foreign).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> registry.register(foreign, "Other", "x-", anUpstream())).as("owner %s", foreign).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(hub.byOwner("other-plugin")).isEmpty();
        assertThat(hub.byVendor("Other")).isEmpty();
        assertThat(hub.byOwner("test-plugin").orElseThrow().upstream()).as("what it had registered is untouched").isSameAs(mine);
    }

    @Test void aPluginCanNotReplaceTakeAwayOrRevokeAnotherPluginsRegistration() {
        var hub = new PluginUpstreamHub();
        var theirs = anUpstream();
        hub.register("other-plugin", "Other", "other-", theirs);
        var registry = context(hostWith(hub), true, 1).service(PluginUpstreamRegistry.class);

        assertThatThrownBy(() -> registry.register("other-plugin", "Other", anUpstream())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.register("test-plugin", "Other", anUpstream())).as("nor its vendor").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.register("test-plugin", "Mine", "other-", anUpstream())).as("nor its prefix").isInstanceOf(IllegalStateException.class);
        registry.unregister(theirs);
        assertThatThrownBy(() -> registry.revoke("other-plugin")).isInstanceOf(IllegalArgumentException.class);

        assertThat(hub.byOwner("other-plugin").orElseThrow().upstream()).isSameAs(theirs);
        assertThat(hub.byOwner("other-plugin").orElseThrow().lifetime().isOver()).isFalse();
        assertThat(hub.byOwner("test-plugin")).isEmpty();
    }

    @Test void aPluginUnregistersAndRevokesWhatItRegisteredAndOnlyThat() {
        var hub = new PluginUpstreamHub();
        var theirs = anUpstream();
        hub.register("other-plugin", "Other", theirs);
        var registry = context(hostWith(hub), true, 1).service(PluginUpstreamRegistry.class);
        var first = anUpstream(); var second = anUpstream();
        registry.register("test-plugin", "Test", first);
        registry.register("test-plugin", "Test", second);

        registry.unregister(first);
        assertThat(hub.byOwner("test-plugin").orElseThrow().upstream()).as("it was replaced by the second").isSameAs(second);
        registry.unregister(null);
        registry.unregister(theirs);
        assertThat(hub.byOwner("other-plugin")).isPresent();
        registry.unregister(second);
        assertThat(hub.byOwner("test-plugin")).isEmpty();

        registry.register("test-plugin", "Test", anUpstream());
        registry.revoke(null);
        registry.revoke("  ");
        assertThat(hub.byOwner("test-plugin")).isPresent();
        registry.revoke("Test-Plugin");
        assertThat(hub.byOwner("test-plugin")).isEmpty();
        assertThat(hub.byOwner("other-plugin")).isPresent();
    }

    @Test void theSameViewAnswersEveryLookupSoWhatOneRegisteredAnotherCanUnregister() {
        var hub = new PluginUpstreamHub();
        var context = context(hostWith(hub), true, 1);
        var byType = context.service(PluginUpstreamRegistry.class);
        var byName = context.service("hub", PluginUpstreamRegistry.class);
        var discovered = context.services(PluginUpstreamRegistry.class).get("hub");

        assertThat(byName).isSameAs(byType);
        assertThat(discovered).isSameAs(byType);
        var mine = anUpstream();
        byType.register("test-plugin", "Test", mine);
        discovered.unregister(mine);
        assertThat(hub.byOwner("test-plugin")).isEmpty();
        assertThat(context.service("hub", Object.class)).as("the table under any type it can stand in for").isSameAs(byType);
    }

    @Test void theTableItselfIsNeverHandedToAPlugin() {
        var hub = new PluginUpstreamHub();
        var context = context(hostWith(hub), true, 1);
        var view = context.service(PluginUpstreamRegistry.class);

        assertThatThrownBy(() -> context.service(PluginUpstreamHub.class)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> context.service("hub", PluginUpstreamHub.class)).isInstanceOf(IllegalArgumentException.class);
        assertThat(context.services(PluginUpstreamHub.class)).as("not among the beans of its own type").isEmpty();
        assertThat(context.services(PluginUpstreamRegistry.class)).containsOnlyKeys("hub");
        assertThat(context.services(PluginUpstreamRegistry.class).get("hub")).isSameAs(view);
        var everything = context.services(Object.class);
        assertThat(everything.get("hub")).as("under a type of the view, the view").isSameAs(view);
        assertThat(everything.get("text")).as("any other bean is itself").isEqualTo("plain bean");
        assertThat(view).isNotSameAs(hub);
    }

    @Test void aPluginWhoseContextWasRevokedRegistersNothingMoreButCanStillTakeItsUpstreamAway() {
        var hub = new PluginUpstreamHub();
        var context = context(hostWith(hub), true, 1);
        var registry = context.service(PluginUpstreamRegistry.class);
        var mine = anUpstream();
        registry.register("test-plugin", "Test", mine);

        context.deactivate();

        assertThatThrownBy(() -> registry.register("test-plugin", "Test", anUpstream())).isInstanceOf(IllegalStateException.class);
        assertThat(hub.byOwner("test-plugin").orElseThrow().upstream()).as("what it had stays until it is taken away").isSameAs(mine);
        registry.unregister(mine);
        assertThat(hub.byOwner("test-plugin")).isEmpty();
        registry.revoke("test-plugin");
    }

    /** The host revokes by the plugin's id, once. What the plugin registers in that very moment must not stay behind. */
    @Test void anUpstreamThatIsRegisteredWhileThePluginIsTakenDownDoesNotStay() {
        var hub = new PluginUpstreamHub();
        hub.register("other-plugin", "Other", anUpstream());
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var late = new PluginUpstreamRegistryView(hub, "test-plugin", () -> asked.getAndIncrement() == 0,
            new PluginApiObserver("test-plugin", audit, logs, routes));
        assertThatThrownBy(() -> late.register("test-plugin", "Test", "test-", anUpstream())).isInstanceOf(IllegalStateException.class);
        assertThat(hub.byOwner("test-plugin")).isEmpty();
        assertThat(hub.byVendor("Test")).isEmpty();
        assertThat(hub.byOwner("other-plugin")).isPresent();
        assertThat(late.isEmpty()).isTrue();
        assertThat(rows()).singleElement().extracting(PluginAuditEntry::outcome, PluginAuditEntry::errorCode)
            .containsExactly(PluginAuditEntry.Outcome.DENIED, "PLUGIN_REVOKED");
    }

    @Test void aTableThatIsNotTheHubIsViewedAllTheSame() {
        var seen = new java.util.ArrayList<String>();
        PluginUpstreamRegistry table = new PluginUpstreamRegistry() {
            @Override public void register(String owner, String vendor, String modelPrefix, PluginUpstream upstream) { seen.add("register " + owner + " " + vendor + " " + modelPrefix); }
            @Override public void unregister(PluginUpstream upstream) { seen.add("unregister"); }
            @Override public void revoke(String owner) { seen.add("revoke " + owner); }
        };
        var host = mock(ApplicationContext.class);
        when(host.getBean(PluginUpstreamRegistry.class)).thenReturn(table);
        var registry = context(host, true, 1).service(PluginUpstreamRegistry.class);
        var mine = anUpstream();

        registry.register("Test-Plugin", "Test", mine);
        registry.register("test-plugin", "Test", "t-", mine);
        assertThatThrownBy(() -> registry.register("other-plugin", "Test", mine)).isInstanceOf(IllegalArgumentException.class);
        registry.unregister(anUpstream());
        registry.unregister(mine);
        registry.revoke("test-plugin");

        assertThat(seen).containsExactly("register test-plugin Test null", "register test-plugin Test t-", "unregister", "revoke test-plugin");
    }

    private PluginHostContext context(ApplicationContext host, boolean enabled, int port) {
        var store = mock(PluginStore.class);
        when(store.security()).thenReturn(Mono.just(new PluginStore.SecurityState(enabled, null, null, null,
            null, null, null, null, false, 0, null)));
        return new PluginHostContext(new PluginStore.Installed("test-plugin", "1", "", "", "", 1, false, "{}", Instant.now()),
            host, store, logs, new PluginApiObserver("test-plugin", audit, logs, routes), Path.of("."),
            URI.create("http://127.0.0.1:" + port + "/"), new tools.jackson.databind.ObjectMapper());
    }
}
