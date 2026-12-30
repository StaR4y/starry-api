package tech.starryapi.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.plugin.sdk.PluginContext.Level;
import tech.starryapi.proxy.PluginEgressException;

/**
 * Stands where the calls of one plugin enter the host and writes each of them down twice: in the audit, which counts identical ones
 * together and is kept, and in the plugin's runtime log, which has every one of them and is not. The plugin takes no part in it and
 * can not leave a call out.
 *
 * <p>It sees calls of the plugin SDK and of the tables and services the host hands out as views (upstreams, prompt injection,
 * egress). What a plugin does with any other bean of the host is a plain method call inside the process; of that there is the line
 * that says the plugin asked for the bean.
 */
final class PluginApiObserver {
    private final String plugin;
    private final PluginAudit audit;
    private final PluginLogs logs;
    private final PluginApiRoutes routes;

    PluginApiObserver(String plugin, PluginAudit audit, PluginLogs logs, PluginApiRoutes routes) {
        this.plugin = plugin;
        this.audit = audit;
        this.logs = logs;
        this.routes = routes;
    }

    /** A request to the service's own HTTP API. {@code path} has no query: what a query carries is not for the audit. */
    Call http(Action action, String method, String path) {
        boolean change = !PluginApiRoutes.verb(method).matches("GET|HEAD|OPTIONS|TRACE");
        return new Call(action, routes.of(method, path), path == null ? "" : path, Map.of(), change);
    }

    /** @param details what else is worth knowing about the call, by name: a field each in the log, a pair each in the audit */
    Call call(Action action, String operation, String target, Map<String, String> details, boolean change) {
        return new Call(action, operation, target, details, change);
    }

    /** Runs a call that answers at once. */
    <T> T run(Call call, java.util.function.Supplier<T> work) {
        try {
            T result = work.get();
            call.succeeded(null);
            return result;
        } catch (RuntimeException | Error failure) {
            call.failed(failure);
            throw failure;
        }
    }

    void sessionOpened(String token) { audit.sessionOpened(token, plugin); }
    void sessionClosed(String token) { audit.sessionClosed(token); }

    /**
     * One call while it runs. The first of the methods that end it counts, and any later one does nothing. The audit has it when it has
     * ended, or, when it takes long, before that ({@link #announce}).
     */
    final class Call {
        private final Action action;
        private final String operation;
        private final String target;
        private final Map<String, String> details;
        private final boolean change;
        private final long start = System.nanoTime();
        private final Instant startedAt = Instant.now();
        private volatile boolean begun;
        /** Shared by the row that says the call is running and the one with its result, when there are two. */
        private volatile String callId;
        private boolean ended;

        private Call(Action action, String operation, String target, Map<String, String> details, boolean change) {
            this.action = action;
            this.operation = operation;
            this.target = target;
            this.details = details;
            this.change = change;
        }

        /** The host has let the call in: when the plugin's context is revoked from here on, the call was cut short and not refused. */
        void begun() {
            begun = true;
            audit.opened(this);
        }

        String actor() { return "plugin:" + plugin; }
        Duration age() { return Duration.ofNanos(System.nanoTime() - start); }
        boolean isAnnounced() { return callId != null; }
        /** The id its rows have, or null when none has been written yet. */
        String id() { return callId; }

        /** The row that says the call is running, once; null when it has ended meanwhile. */
        synchronized PluginAuditEntry announce() {
            if (ended || callId != null) return null;
            callId = UUID.randomUUID().toString();
            return entry(Outcome.REQUESTED, null, "", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }

        void succeeded(Integer status) { end(Outcome.SUCCEEDED, status, "", null); }

        /** This service's HTTP API answered: 401, 403 and 429 are its refusals. */
        void answered(int status) {
            if (status < 400) succeeded(status);
            else end(status == 401 || status == 403 || status == 429 ? Outcome.DENIED : Outcome.FAILED, status, "", null);
        }

        /** A server outside answered: its refusal is an answer like any other, and none of this service's. */
        void answeredByRemote(int status) {
            if (status < 400) succeeded(status);
            else end(Outcome.FAILED, status, "", null);
        }

        /** The plugin went away before there was an answer, or the host cut the call because the plugin's context was {@code revoked}. */
        void cancelled(boolean revoked) { end(Outcome.CANCELLED, null, revoked ? PluginRefusal.REVOKED : "", null); }

        void refused(String code, Throwable refusal) { end(Outcome.DENIED, null, code, refusal); }

        void failed(Throwable failure) { failed(null, failure); }

        void failed(Integer status, Throwable failure) {
            if (failure instanceof PluginRefusal refusal) {
                if (begun && refusal.code().equals(PluginRefusal.REVOKED)) cancelled(true);
                else end(Outcome.DENIED, null, refusal.code(), null);
            }
            // What the host's interfaces throw for a request they do not take.
            else if (failure instanceof IllegalArgumentException) end(Outcome.DENIED, null, "INVALID_REQUEST", failure);
            else if (failure instanceof java.util.concurrent.TimeoutException) end(Outcome.TIMEOUT, status, "TIMEOUT", failure);
            else if (failure instanceof PluginEgressException egress) {
                end(Outcome.FAILED, status, egress.requestMayHaveBeenSent() ? "NO_ANSWER" : "NOT_SENT", failure);
            } else end(Outcome.FAILED, status, "", failure);
        }

        private void end(Outcome outcome, Integer status, String code, Throwable failure) {
            synchronized (this) {
                if (ended) return;
                ended = true;
            }
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            String error = !code.isEmpty() || failure == null ? code : PluginThrown.nameOf(failure);
            audit.plugin(entry(outcome, status, error, millis), change);
            // Only now: in between, its first row would look like one of a call that never ended.
            audit.closed(this);

            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("operation", operation);
            if (!target.isEmpty()) fields.put("target", target);
            fields.put("outcome", outcome);
            if (status != null) fields.put("status", status);
            if (!error.isEmpty()) fields.put("code", error);
            fields.put("duration_ms", millis);
            fields.putAll(details);
            Level level = outcome == Outcome.SUCCEEDED || outcome == Outcome.CANCELLED ? change ? Level.INFO : Level.DEBUG : Level.WARN;
            logs.api(plugin, level, action.name(), fields, failure);
        }

        private PluginAuditEntry entry(Outcome outcome, Integer status, String code, long millis) {
            return new PluginAuditEntry(PluginAuditEntry.Source.PLUGIN, callId, plugin, actor(), plugin, "", action, operation, target,
                outcome, status, code, PluginLogs.pairs(details), 1, millis, millis, startedAt, Instant.now());
        }
    }
}
