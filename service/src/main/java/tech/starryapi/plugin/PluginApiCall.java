package tech.starryapi.plugin;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.netty.channel.AbortedException;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.common.ApiException;
import tech.starryapi.common.GlobalExceptionHandler;

/**
 * One call of the plugin management API while it runs: who made it, which route it is, and what the code that carries it out
 * learns on the way ({@link #note}, {@link #plugin}). {@link PluginAudit} writes it down.
 */
final class PluginApiCall {
    private static final Pattern ADDRESS = Pattern.compile("[0-9A-Fa-f:.%a-z]{2,64}");

    /** How a call ended: the outcome, and the status and code its caller was told. There is no status when nobody was told. */
    record Result(PluginAuditEntry.Outcome outcome, Integer status, String code, String exception) {
        static final Result SUCCEEDED = new Result(PluginAuditEntry.Outcome.SUCCEEDED, 200, "", "");

        /** The same reading of an exception that {@link tech.starryapi.common.GlobalExceptionHandler} gives the caller. */
        static Result of(Throwable failure) {
            if (failure instanceof ApiException api) {
                int status = api.getStatus().value();
                String code = api.getCode() == null ? "" : api.getCode();
                var outcome = switch (status) {
                    case 401, 403, 429 -> PluginAuditEntry.Outcome.DENIED;
                    default -> code.equals(PluginRuntime.TIMEOUT_CODE) || code.equals(PluginRuntime.BUSY_CODE)
                        ? PluginAuditEntry.Outcome.TIMEOUT : PluginAuditEntry.Outcome.FAILED;
                };
                return new Result(outcome, status, code, api.getCause() == null ? "" : PluginThrown.nameOf(api.getCause()));
            }
            if (failure instanceof WebExchangeBindException) return new Result(PluginAuditEntry.Outcome.FAILED, 400, "VALIDATION_ERROR", "");
            if (failure instanceof ResponseStatusException response) {
                return new Result(PluginAuditEntry.Outcome.FAILED, response.getStatusCode().value(),
                    GlobalExceptionHandler.codeOf(response.getStatusCode()), "");
            }
            if (failure instanceof DataBufferLimitException) return new Result(PluginAuditEntry.Outcome.FAILED, 413, "PAYLOAD_TOO_LARGE", "");
            if (isBrokenOff(failure)) return new Result(PluginAuditEntry.Outcome.CANCELLED, null, "REQUEST_INCOMPLETE", "");
            return new Result(PluginAuditEntry.Outcome.FAILED, 500, "INTERNAL_ERROR", PluginThrown.nameOf(failure));
        }

        /**
         * Whether the caller's connection broke before the request was there as a whole, so that nothing ran. It was closed, or reset,
         * which is an exception of its own on each system.
         */
        private static boolean isBrokenOff(Throwable failure) {
            return failure instanceof AbortedException
                || failure instanceof IOException && String.valueOf(failure.getMessage()).contains("Connection reset");
        }
    }

    private final String id = UUID.randomUUID().toString();
    private final long start = System.nanoTime();
    private final Instant startedAt = Instant.now();
    private final AdminPrincipal principal;
    private final PluginAuditEntry.Action action;
    private final String operation;
    private final String actor;
    private final String actorName;
    private final String clientAddress;
    private final StringBuilder detail = new StringBuilder();
    private volatile String plugin;
    private volatile boolean recorded;

    /** @param throughPlugin the plugin that makes the call with a session the host gave it, or null for a person */
    PluginApiCall(PluginAuditEntry.Action action, String operation, String plugin, AdminPrincipal principal, String throughPlugin,
                  String clientAddress) {
        this.principal = principal;
        this.action = action;
        this.operation = operation;
        this.plugin = plugin == null ? "" : plugin;
        // A plugin calls as Root. The audit says which plugin it was, and not that Root did it.
        this.actor = throughPlugin != null ? "plugin:" + throughPlugin : principal == null ? "" : principal.userId();
        this.actorName = throughPlugin != null ? throughPlugin : principal == null ? "" : principal.username();
        this.clientAddress = clientAddress;
    }

    /** The call {@code exchange} makes, named by the route that was matched for it. */
    static PluginApiCall of(ServerWebExchange exchange, PluginAuditEntry.Action action, String plugin, AdminPrincipal principal,
                            String throughPlugin) {
        return new PluginApiCall(action, route(exchange), plugin, principal, throughPlugin, clientAddress(exchange));
    }

    /**
     * The call of somebody who has signed in and is no administrator. It says who it was and which route, and not what the caller
     * can make up, which is the plugin it names and the address in a header: each of those would be a line of its own.
     */
    static PluginApiCall refused(ServerWebExchange exchange, PluginAuditEntry.Action action, AdminPrincipal principal, String throughPlugin) {
        return new PluginApiCall(action, route(exchange), "", principal, throughPlugin, connectionAddress(exchange));
    }

    private static String route(ServerWebExchange exchange) {
        Object route = exchange.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String path = route == null ? exchange.getRequest().getPath().pathWithinApplication().value() : route.toString();
        return exchange.getRequest().getMethod().name() + " " + path;
    }

    private static String connectionAddress(ServerWebExchange exchange) {
        var remote = exchange.getRequest().getRemoteAddress();
        return remote == null || remote.getAddress() == null ? "" : remote.getAddress().getHostAddress();
    }

    /**
     * Where the call came from: the first address of {@code X-Forwarded-For} when a proxy sent one, with the address the
     * connection itself came from. The header can be forged, so both are written.
     */
    private static String clientAddress(ServerWebExchange exchange) {
        String socket = connectionAddress(exchange);
        String forwarded = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (forwarded == null) return socket;
        String first = forwarded.split(",", 2)[0].strip();
        if (first.isEmpty() || first.equals(socket) || !ADDRESS.matcher(first).matches()) return socket;
        return socket.isEmpty() ? first : first + " via " + socket;
    }

    /** The id its rows have. */
    String id() { return id; }
    AdminPrincipal principal() { return principal; }
    String actor() { return actor; }
    PluginAuditEntry.Action action() { return action; }

    /** The plugin the call turned out to be about, for a call that does not name one (an upload). */
    void plugin(String id) { plugin = id; }

    /** Something worth keeping with the call. Never a configuration, a body, a password or a code. */
    synchronized PluginApiCall note(String name, Object value) {
        if (value != null) {
            if (!detail.isEmpty()) detail.append(' ');
            detail.append(PluginLogs.pairs(Map.of(name, value)));
        }
        return this;
    }

    private synchronized String detail() { return detail.toString(); }

    /** The row that says the call is about to run. */
    PluginAuditEntry requested() { return entry(PluginAuditEntry.Outcome.REQUESTED, null, "", detail(), 0); }

    /**
     * The row that says the call succeeded, for a change that is written in the same transaction as its audit. Call
     * {@link #recorded} once that transaction is through, so that the result is not written twice.
     */
    PluginAuditEntry succeeded() { return result(Result.SUCCEEDED); }

    void recorded() { recorded = true; }
    boolean isRecorded() { return recorded; }

    PluginAuditEntry result(Result result) {
        String text = detail();
        if (!result.exception().isEmpty()) text = (text.isEmpty() ? "" : text + " ") + "exception=" + result.exception();
        return entry(result.outcome(), result.status(), result.code(), text, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private PluginAuditEntry entry(PluginAuditEntry.Outcome outcome, Integer status, String code, String text, long millis) {
        return new PluginAuditEntry(PluginAuditEntry.Source.MANAGEMENT, id, plugin, actor, actorName, clientAddress, action, operation, "",
            outcome, status, code, text, 1, millis, millis, startedAt, Instant.now());
    }
}
