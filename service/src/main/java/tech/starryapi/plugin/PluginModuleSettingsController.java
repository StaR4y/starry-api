package tech.starryapi.plugin;

import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiResponse;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tools.jackson.databind.JsonNode;

/**
 * The settings pages and panels of plugins, for every administrator. What these calls write to the audit is Root's to read, so an
 * administrator can not write there without end: {@link #allowed}.
 */
@RestController
public class PluginModuleSettingsController {
    /** The changes an administrator can make in a minute, of each kind. Nobody does as much by hand. */
    static final int CHANGES_PER_MINUTE = 100;

    private final PluginModuleSettingsService settings;
    private final AdminAuth auth;
    private final PluginAudit audit;

    public PluginModuleSettingsController(PluginModuleSettingsService settings, AdminAuth auth, PluginAudit audit) {
        this.settings = settings;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping("/system/plugin-settings")
    public Mono<ApiResponse<List<PluginDtos.SettingPage>>> pages(ServerWebExchange exchange) {
        auth.verifyAdmin(exchange);
        return Mono.just(ApiResponse.ok(settings.pages()));
    }

    @GetMapping("/admin/plugin-modules/{pluginId}/settings")
    public Mono<ApiResponse<PluginDtos.ModuleSettings>> get(ServerWebExchange exchange, @PathVariable String pluginId) {
        var call = begin(exchange, Action.VIEW_SETTINGS, pluginId);
        return audit.poll(call, Mono.empty(), false, () -> settings.view(pluginId)).map(ApiResponse::ok);
    }

    @PutMapping("/admin/plugin-modules/{pluginId}/settings")
    public Mono<ApiResponse<PluginDtos.ModuleSettings>> save(
        ServerWebExchange exchange,
        @PathVariable String pluginId,
        @RequestBody Mono<JsonNode> body
    ) {
        var call = begin(exchange, Action.SAVE_SETTINGS, pluginId);
        return audit.change(call, allowed(call, pluginId), () -> body.flatMap(values -> settings.save(pluginId, values, call)))
            .map(ApiResponse::ok);
    }

    /**
     * A command from the plugin's own panel in the console; the plugin decides which commands it accepts. One that it declared
     * as a write is recorded each time; a panel repeats the others on a timer, and of those the ones that fail are.
     */
    @PostMapping("/admin/plugin-modules/{pluginId}/rpc")
    public Mono<ApiResponse<PluginDtos.DebugResult>> rpc(
        ServerWebExchange exchange,
        @PathVariable String pluginId,
        @Valid @RequestBody Mono<PluginDtos.ModuleRpc> body
    ) {
        var call = begin(exchange, Action.MODULE_RPC, pluginId);
        return body.doOnError(malformed -> audit.count(call, malformed)).flatMap(command -> {
            call.note("command", command.command());
            return settings.writes(pluginId, command.command())
                ? audit.change(call, allowed(call, pluginId), () -> settings.rpc(pluginId, command, call))
                : audit.poll(call, Mono.empty(), true, () -> settings.rpc(pluginId, command, call));
        }).map(ApiResponse::ok);
    }

    /** Fails when there is nothing here to be changed, or the administrator has changed enough for now. */
    private Mono<Void> allowed(PluginApiCall call, String pluginId) {
        return settings.requirePage(pluginId).then(audit.atMost(CHANGES_PER_MINUTE, call));
    }

    private PluginApiCall begin(ServerWebExchange exchange, Action action, String pluginId) {
        exchange.getResponse().getHeaders().setCacheControl(CacheControl.noStore());
        return audit.begin(auth, exchange, action, pluginId);
    }
}
