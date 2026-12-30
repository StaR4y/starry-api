package tech.starryapi.plugin;

import jakarta.validation.Valid;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiException;
import tech.starryapi.common.ApiResponse;
import tech.starryapi.common.Hashing;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.sdk.PluginContext;

/**
 * The plugin management API, for Root only. Every method says what kind of call it is and leaves writing it down to
 * {@link PluginAudit}: what changes something or runs a plugin's code is recorded before it runs and with its result, the
 * configuration of a plugin each time it is read, and what the page polls when it is refused.
 */
@RestController
@RequestMapping("/admin/plugins")
public class PluginAdminController {
    private static final Set<String> SOURCES = Set.of("MANAGEMENT", "PLUGIN", "LEGACY");
    private static final Set<String> OUTCOMES = Arrays.stream(PluginAuditEntry.Outcome.values()).map(Enum::name).collect(Collectors.toSet());
    private static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,64}");
    private static final int MAX_CODES = 100;
    private final AdminAuth auth;
    private final PluginSecurityService security;
    private final PluginRuntime runtime;
    private final PluginStore store;
    private final PluginLogs logs;
    private final PluginAudit audit;

    public PluginAdminController(AdminAuth auth, PluginSecurityService security, PluginRuntime runtime,
                                 PluginStore store, PluginLogs logs, PluginAudit audit) {
        this.auth = auth;
        this.security = security;
        this.runtime = runtime;
        this.store = store;
        this.logs = logs;
        this.audit = audit;
    }

    @GetMapping
    public Mono<ApiResponse<PluginDtos.Status>> status(ServerWebExchange exchange) {
        return poll(exchange, Action.VIEW_PLUGINS, "", actor -> security.root(actor)
            .flatMap(user -> store.security().zipWith(runtime.list())
                .map(result -> new PluginDtos.Status(true, result.getT1().enabled(), runtime.disabled(),
                    runtime.restartRequired(), PluginSecurityService.maskEmail(user.getEmail()), "1", result.getT2(),
                    runtime.restartReasons(), PluginHostContext.SDK_VERSION))));
    }

    @PostMapping("/verification")
    public Mono<ApiResponse<PluginDtos.Challenge>> code(ServerWebExchange exchange, @Valid @RequestBody Mono<PluginDtos.SendCode> body) {
        return change(exchange, Action.SEND_CODE, "", (actor, call) -> body
            .flatMap(request -> security.send(actor, session(exchange), request.password(), call)));
    }

    @PostMapping("/developer-mode")
    public Mono<ApiResponse<Boolean>> enable(ServerWebExchange exchange, @Valid @RequestBody Mono<PluginDtos.Enable> body) {
        return change(exchange, Action.DEVELOPER_MODE_ON, "", (actor, call) -> body
            .flatMap(request -> security.enable(actor, session(exchange), request, call).thenReturn(true)));
    }

    @DeleteMapping("/developer-mode")
    public Mono<ApiResponse<Boolean>> disable(ServerWebExchange exchange) {
        return change(exchange, Action.DEVELOPER_MODE_OFF, "", (actor, call) -> security.disable(actor)
            // Off from here on, also when stopping a plugin then fails.
            .doOnSuccess(ignored -> call.note("developer_mode", "off"))
            .then(runtime.stopAll())
            .doOnNext(left -> { if (!left.isEmpty()) call.note("not_stopped", String.join(",", left)); })
            .thenReturn(true));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<ApiResponse<Boolean>> upload(ServerWebExchange exchange, @RequestPart("file") Mono<FilePart> file) {
        return change(exchange, Action.INSTALL, "", (actor, call) -> runtime.requireMode().then(file)
            .flatMap(part -> runtime.install(part, call).thenReturn(true)));
    }

    @PostMapping("/{id}/actions/{action}")
    public Mono<ApiResponse<Boolean>> action(ServerWebExchange exchange, @PathVariable String id, @PathVariable String action) {
        Action kind = switch (action) {
            case "start" -> Action.START;
            case "stop" -> Action.STOP;
            case "reload" -> Action.RELOAD;
            case "remove" -> Action.REMOVE;
            default -> Action.UNKNOWN;
        };
        return change(exchange, kind, id, (actor, call) -> runtime.action(id, action, call).thenReturn(true));
    }

    /** The configuration as it is stored, which can hold credentials: written down each time, and not answered when that fails. */
    @GetMapping("/{id}/config")
    public Mono<ApiResponse<String>> config(ServerWebExchange exchange, @PathVariable String id) {
        var call = begin(exchange, Action.READ_CONFIG, id);
        return audit.read(call, security.root(call.principal()), () -> runtime.configuration(id)).map(ApiResponse::ok);
    }

    @PutMapping("/{id}/config")
    public Mono<ApiResponse<Boolean>> configure(ServerWebExchange exchange, @PathVariable String id,
                                               @Valid @RequestBody Mono<PluginDtos.Configure> body) {
        return change(exchange, Action.CONFIGURE, id, (actor, call) -> body
            .flatMap(request -> runtime.configure(id, request.json()))
            .doOnNext(changed -> call.note("changed", PluginConfig.names(changed))).thenReturn(true));
    }

    @PostMapping("/{id}/debug")
    public Mono<ApiResponse<PluginDtos.DebugResult>> debug(ServerWebExchange exchange, @PathVariable String id,
                                                         @Valid @RequestBody Mono<PluginDtos.Debug> body) {
        return change(exchange, Action.DEBUG, id, (actor, call) -> body.flatMap(request -> {
            call.note("command", request.command());
            return runtime.debug(id, request);
        }));
    }

    /**
     * @param source MANAGEMENT, PLUGIN or LEGACY
     * @param outcome one or several outcomes, separated by commas
     * @param q part of the API, the target, the caller, the plugin, the code or the detail
     * @param action one or several actions, separated by commas: what a reader calls by a name of the page's that is not in the row.
     *     With {@code q} a row is listed when either of the two fits.
     */
    @GetMapping("/audit")
    public Mono<ApiResponse<List<PluginDtos.Audit>>> audit(ServerWebExchange exchange,
        @RequestParam(defaultValue = "") String plugin, @RequestParam(defaultValue = "0") long before,
        @RequestParam(defaultValue = "") String source, @RequestParam(defaultValue = "") String outcome,
        @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String action,
        @RequestParam(defaultValue = "100") int limit) {
        return poll(exchange, Action.VIEW_AUDIT, plugin, actor -> security.root(actor)
            .then(Mono.fromSupplier(() -> new PluginStore.AuditQuery(plugin.strip(), Math.max(0, before),
                String.join(",", codes(source, SOURCES, 1)), String.join(",", codes(outcome, OUTCOMES, OUTCOMES.size())), q.strip(),
                String.join(",", codes(action, null, MAX_CODES)), Math.clamp(limit, 1, 200))))
            .flatMap(query -> (before > 0 ? Mono.<Void>empty() : audit.flushForReader())
                .then(audit.withRunning(() -> store.audits(query).collectList()))));
    }

    /** How often the plugin API was called in the last {@code hours}, by whom, and how much of it was refused or failed. */
    @GetMapping("/audit/summary")
    public Mono<ApiResponse<PluginDtos.AuditSummary>> auditSummary(ServerWebExchange exchange,
        @RequestParam(defaultValue = "24") int hours) {
        return poll(exchange, Action.VIEW_AUDIT, "", actor -> security.root(actor).then(audit.flushForReader())
            .then(Mono.defer(() -> store.usage(Instant.now().minus(Duration.ofHours(Math.clamp(hours, 1, 90 * 24)))))));
    }

    /**
     * @param after the sequence of the last entry the caller has: what follows it, from there on when it is more than {@code limit};
     *     without it the newest entries
     * @param before the sequence of the first entry the caller has: the newest of what was written before it
     * @param level the least level: DEBUG, INFO, WARN or ERROR
     * @param source HOST, API or PLUGIN
     * @param q part of the message, the event, a field, the plugin or the error
     * @param event one or several events, separated by commas; with {@code q} an entry is listed when either of the two fits
     * @param outcome one or several outcomes of a plugin's calls, in the same way
     */
    @GetMapping("/logs")
    public Mono<ApiResponse<List<PluginDtos.Log>>> logs(ServerWebExchange exchange,
        @RequestParam(defaultValue = "") String plugin, @RequestParam(defaultValue = "0") long after,
        @RequestParam(defaultValue = "0") long before,
        @RequestParam(defaultValue = "") String level, @RequestParam(defaultValue = "") String source,
        @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String event,
        @RequestParam(defaultValue = "") String outcome, @RequestParam(defaultValue = "500") int limit) {
        return poll(exchange, Action.VIEW_LOGS, plugin, actor -> security.root(actor).then(Mono.fromSupplier(() ->
            logs.list(new PluginLogs.Query(plugin.strip(), Math.max(0, after), Math.max(0, before),
                choice(PluginContext.Level.class, level), choice(PluginLogs.Source.class, source), q,
                Set.copyOf(codes(event, null, MAX_CODES)), Set.copyOf(codes(outcome, OUTCOMES, OUTCOMES.size())), limit)))));
    }

    private interface Work<T> {
        Mono<T> run(AdminPrincipal actor, PluginApiCall call);
    }

    /** Anybody but an administrator is refused here; that it is Root is for the caller of this to check. */
    private PluginApiCall begin(ServerWebExchange exchange, Action action, String plugin) {
        exchange.getResponse().getHeaders().setCacheControl(CacheControl.noStore());
        return audit.begin(auth, exchange, action, plugin);
    }

    private <T> Mono<ApiResponse<T>> change(ServerWebExchange exchange, Action action, String plugin, Work<T> work) {
        var call = begin(exchange, action, plugin);
        return audit.change(call, security.root(call.principal()), () -> work.run(call.principal(), call)).map(ApiResponse::ok);
    }

    /** {@code work} checks for Root itself: some of these need the account. */
    private <T> Mono<ApiResponse<T>> poll(ServerWebExchange exchange, Action action, String plugin,
                                          Function<AdminPrincipal, Mono<T>> work) {
        var call = begin(exchange, action, plugin);
        return audit.poll(call, Mono.empty(), false, () -> work.apply(call.principal())).map(ApiResponse::ok);
    }

    private static <E extends Enum<E>> E choice(Class<E> type, String value) {
        if (value.isBlank()) return null;
        return Arrays.stream(type.getEnumConstants()).filter(known -> known.name().equalsIgnoreCase(value.strip())).findFirst()
            .orElseThrow(() -> unknown(value));
    }

    /**
     * The codes in a list that is separated by commas. One that does not exist is refused: ignored, it would show as nothing found.
     *
     * @param known what there is, or null when the list is not the server's: a plugin names its own events
     */
    private static List<String> codes(String list, Set<String> known, int most) {
        List<String> codes = Arrays.stream(list.split(",")).map(code -> code.strip().toUpperCase(Locale.ROOT)).filter(code -> !code.isEmpty())
            .distinct().toList();
        for (String code : codes) if (known == null ? !CODE.matcher(code).matches() : !known.contains(code)) throw unknown(code);
        if (codes.size() > most) throw unknown(list);
        return codes;
    }

    private static ApiException unknown(String filter) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_FILTER", "不支持的筛选条件：" + PluginLogText.clean(filter, 40));
    }

    private static String session(ServerWebExchange exchange) {
        String token = exchange.getRequest().getHeaders().getFirst("X-Admin-Token");
        if (token == null) token = exchange.getRequest().getHeaders().getFirst("Authorization");
        return Hashing.sha256(token == null ? "" : token);
    }
}
