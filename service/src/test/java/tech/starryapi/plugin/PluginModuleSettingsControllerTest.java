package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiException;
import tech.starryapi.common.GlobalExceptionHandler;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;

/** What an administrator who is not Root may do with a plugin: its settings page and its panel, and what of it is in the audit. */
class PluginModuleSettingsControllerTest {
    private final AdminAuth auth = mock(AdminAuth.class);
    private final PluginModuleSettingsService settings = mock(PluginModuleSettingsService.class);
    private final PluginStore store = mock(PluginStore.class);
    private final List<PluginAuditEntry> rows = PluginTestSupport.collectRows(store);
    private final PluginLogs logs = new PluginLogs();
    private final PluginAudit audit = PluginTestSupport.audit(store, logs);
    private WebTestClient client;

    @BeforeEach void setup() {
        when(auth.verifyAdmin(any())).thenReturn(new AdminPrincipal("admin-7", "helper", "ADMIN", null, false));
        when(settings.view("sample")).thenReturn(Mono.just(page()));
        when(settings.requirePage("sample")).thenReturn(Mono.empty());
        client = WebTestClient.bindToController(new PluginModuleSettingsController(settings, auth, audit))
            .controllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static PluginDtos.ModuleSettings page() {
        return new PluginDtos.ModuleSettings("sample", "Sample", "", List.of(), Map.of("enabled", true), List.of(), "");
    }

    private List<PluginAuditEntry> rows() { audit.flush(); return rows; }

    private WebTestClient.ResponseSpec rpc(String command) {
        return client.post().uri("/admin/plugin-modules/sample/rpc").header("Content-Type", "application/json")
            .bodyValue(Map.of("command", command, "json", "{\"rule\":\"private-value\"}")).exchange();
    }

    @Test void savingIsWrittenBeforeAndAfterWithTheNamesOfWhatChanged() {
        when(settings.save(eq("sample"), any(), any())).thenAnswer(call -> {
            call.<PluginApiCall>getArgument(2).note("changed", "enabled");
            return Mono.just(page());
        });
        client.put().uri("/admin/plugin-modules/sample/settings").header("Content-Type", "application/json").bodyValue("{\"enabled\":\"private-value\"}")
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.data.config.enabled").isEqualTo(true);
        assertThat(rows()).extracting(PluginAuditEntry::action, PluginAuditEntry::outcome, PluginAuditEntry::actor, PluginAuditEntry::detail)
            .containsExactly(tuple(Action.SAVE_SETTINGS, Outcome.REQUESTED, "admin-7", ""), tuple(Action.SAVE_SETTINGS, Outcome.SUCCEEDED, "admin-7", "changed=enabled"));
        assertThat(rows().toString()).doesNotContain("private-value");
    }

    @Test void viewingLeavesNoLine() {
        client.get().uri("/admin/plugin-modules/sample/settings").exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");
        assertThat(rows()).isEmpty();
    }

    @Test void aWriteCommandOfThePanelIsRecordedAndARepeatedReadIsNot() {
        when(settings.writes("sample", "rule.save")).thenReturn(true);
        when(settings.rpc(eq("sample"), any(), any())).thenReturn(Mono.just(new PluginDtos.DebugResult("{\"ok\":true,\"x\":\"private-answer\"}", 2)));
        rpc("panel.state").expectStatus().isOk();
        assertThat(rows()).isEmpty();
        rpc("rule.save").expectStatus().isOk().expectBody().jsonPath("$.data.json").isEqualTo("{\"ok\":true,\"x\":\"private-answer\"}");
        assertThat(rows()).hasSize(2).allSatisfy(row -> {
            assertThat(row.action()).isEqualTo(Action.MODULE_RPC);
            assertThat(row.operation()).isEqualTo("POST /admin/plugin-modules/{pluginId}/rpc");
            assertThat(row.detail()).isEqualTo("command=rule.save");
        });
        assertThat(rows().toString()).doesNotContain("private-");
    }

    @Test void aReadThatFailsIsALineToo() {
        when(settings.rpc(eq("sample"), any(), any())).thenReturn(Mono.error(new ApiException(HttpStatus.BAD_GATEWAY, "PLUGIN_OPERATION_FAILED", "no")));
        for (int i = 0; i < 4; i++) rpc("panel.state").expectStatus().isEqualTo(502);
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.calls()).isEqualTo(4);
            assertThat(row.outcome()).isEqualTo(Outcome.FAILED);
            assertThat(row.detail()).isEqualTo("command=panel.state");
        });
    }

    @Test void aWriteCommandDoesNotRunWithoutItsLine() {
        when(settings.writes("sample", "rule.save")).thenReturn(true);
        when(store.append(anyList())).thenReturn(Mono.error(new IllegalStateException()));
        rpc("rule.save").expectStatus().isEqualTo(503).expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_AUDIT_UNAVAILABLE");
        verify(settings, never()).rpc(any(), any(), any());
    }

    /** An administrator who is not Root can not fill the audit, or keep the plugin busy: what does not exist writes nothing down. */
    @Test void whatIsNotThereIsRefusedBeforeAnythingIsWritten() {
        when(settings.requirePage("missing")).thenReturn(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "PLUGIN_SETTINGS_UNAVAILABLE", "no")));
        when(settings.writes("missing", "rule.save")).thenReturn(true);
        for (int i = 0; i < 3; i++) {
            client.put().uri("/admin/plugin-modules/missing/settings").header("Content-Type", "application/json").bodyValue("{\"a\":1}")
                .exchange().expectStatus().isNotFound();
        }
        client.post().uri("/admin/plugin-modules/missing/rpc").header("Content-Type", "application/json")
            .bodyValue(Map.of("command", "rule.save", "json", "{}")).exchange().expectStatus().isNotFound();
        verify(settings, never()).save(any(), any(), any());
        verify(settings, never()).rpc(any(), any(), any());
        assertThat(rows()).extracting(PluginAuditEntry::action, PluginAuditEntry::outcome, PluginAuditEntry::calls, PluginAuditEntry::errorCode)
            .containsExactlyInAnyOrder(tuple(Action.SAVE_SETTINGS, Outcome.FAILED, 3L, "PLUGIN_SETTINGS_UNAVAILABLE"),
                tuple(Action.MODULE_RPC, Outcome.FAILED, 1L, "PLUGIN_SETTINGS_UNAVAILABLE"));
    }

    @Test void anAdministratorCanSaveSoOftenInAMinute() {
        when(settings.save(eq("sample"), any(), any())).thenReturn(Mono.just(page()));
        when(settings.writes("sample", "rule.save")).thenReturn(true);
        for (int i = 0; i < PluginModuleSettingsController.CHANGES_PER_MINUTE; i++) {
            client.put().uri("/admin/plugin-modules/sample/settings").header("Content-Type", "application/json").bodyValue("{}")
                .exchange().expectStatus().isOk();
        }
        client.put().uri("/admin/plugin-modules/sample/settings").header("Content-Type", "application/json").bodyValue("{}")
            .exchange().expectStatus().isEqualTo(429).expectBody().jsonPath("$.error.code").isEqualTo("PLUGIN_TOO_MANY_CHANGES");
        verify(settings, times(PluginModuleSettingsController.CHANGES_PER_MINUTE)).save(any(), any(), any());
        assertThat(rows()).filteredOn(row -> "PLUGIN_TOO_MANY_CHANGES".equals(row.errorCode())).singleElement()
            .extracting(PluginAuditEntry::outcome).isEqualTo(Outcome.DENIED);

        // Reading goes on, and so does somebody else.
        when(settings.rpc(eq("sample"), any(), any())).thenReturn(Mono.just(new PluginDtos.DebugResult("{}", 1)));
        for (int i = 0; i < 5; i++) rpc("panel.state").expectStatus().isOk();
        when(auth.verifyAdmin(any())).thenReturn(new AdminPrincipal("admin-8", "other", "ADMIN", null, false));
        client.put().uri("/admin/plugin-modules/sample/settings").header("Content-Type", "application/json").bodyValue("{}")
            .exchange().expectStatus().isOk();
    }

    /** A body that is not a command is refused before the plugin is known, and is a line all the same. */
    @Test void aBodyThatIsNoCommandIsALine() {
        for (int i = 0; i < 2; i++) {
            client.post().uri("/admin/plugin-modules/sample/rpc").header("Content-Type", "application/json").bodyValue("{\"command\":")
                .exchange().expectStatus().isBadRequest();
        }
        assertThat(rows()).singleElement().extracting(PluginAuditEntry::action, PluginAuditEntry::outcome, PluginAuditEntry::calls)
            .containsExactly(Action.MODULE_RPC, Outcome.FAILED, 2L);
        verify(settings, never()).rpc(any(), any(), any());
    }

    @Test void nobodyElseGetsIn() {
        when(auth.verifyAdmin(any())).thenThrow(new ApiException(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED", "no"));
        when(auth.verifyAllowFirstLogin(any())).thenReturn(new AdminPrincipal("user-1", "someone", "USER", null, false));
        client.get().uri("/system/plugin-settings").exchange().expectStatus().isForbidden();
        client.get().uri("/admin/plugin-modules/sample/settings").exchange().expectStatus().isForbidden();
        rpc("rule.save").expectStatus().isForbidden();
        client.put().uri("/admin/plugin-modules/sample/settings").header("Content-Type", "application/json").bodyValue("{}").exchange().expectStatus().isForbidden();
        verifyNoInteractions(settings);
        assertThat(rows()).extracting(PluginAuditEntry::action).containsExactlyInAnyOrder(Action.VIEW_SETTINGS, Action.MODULE_RPC, Action.SAVE_SETTINGS);
    }
}
