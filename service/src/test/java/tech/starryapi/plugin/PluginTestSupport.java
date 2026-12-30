package tech.starryapi.plugin;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.admin.SystemMaintenanceTaskGate;

/** What stands around the plugin runtime in a test that is not about it: the audit, the names of the routes, a call of the management API. */
final class PluginTestSupport {
    static final AdminPrincipal ROOT = new AdminPrincipal("root", "root-name", "ADMIN", null, false);

    private PluginTestSupport() {}

    /** A call of the management API as a controller begins one. */
    static PluginApiCall call() {
        return call(PluginAuditEntry.Action.START, "");
    }

    static PluginApiCall call(PluginAuditEntry.Action action, String plugin) {
        return new PluginApiCall(action, "POST /admin/plugins/test", plugin, ROOT, null, "127.0.0.1");
    }

    /** Knows no route: every path is {@code METHOD *}. */
    @SuppressWarnings("unchecked")
    static PluginApiRoutes routes() {
        return new PluginApiRoutes((ObjectProvider<RequestMappingHandlerMapping>) mock(ObjectProvider.class));
    }

    static PluginAudit audit(PluginStore store, PluginLogs logs) {
        return new PluginAudit(store, logs, SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction());
    }

    static PluginApiObserver observer(String plugin, PluginAudit audit, PluginLogs logs) {
        return new PluginApiObserver(plugin, audit, logs, routes());
    }

    static PluginApiObserver observer(String plugin, PluginLogs logs) {
        return observer(plugin, audit(mock(PluginStore.class), logs), logs);
    }

    /** Has {@code store} take every row that is appended and returns where they go. */
    static List<PluginAuditEntry> collectRows(PluginStore store) {
        List<PluginAuditEntry> rows = new CopyOnWriteArrayList<>();
        when(store.append(anyList())).thenAnswer(invocation -> Mono.fromRunnable(() -> rows.addAll(invocation.getArgument(0))));
        return rows;
    }
}
