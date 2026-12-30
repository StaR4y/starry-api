package tech.starryapi.plugin;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiException;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.plugin.sdk.PluginContext;

/**
 * The audit of the plugin API, written by the host where a call crosses its boundary and by nobody else:
 *
 * <ul>
 * <li>a call of the plugin management API. One that changes something is written before it runs, and a call that can not be
 * written does not run; its result follows as a second row with the same call id, which the list shows as one line. What a page
 * polls is written only when it is refused.</li>
 * <li>a call a plugin makes to the host API ({@link #plugin}). These come from request threads and in numbers, so they are
 * collected in memory and written in the background: the first of its kind within seconds, and identical ones that follow counted
 * together, as one row in each {@link #CHANGE_WINDOW} or {@link #READ_WINDOW}. One that is still running after {@link #LONG_CALL} is
 * written like a change: once as requested, and once with its result.</li>
 * </ul>
 *
 * No call is left out while the service runs, however many there are: a caller who makes too many different ones gets them counted
 * together ({@link Key#many}), and when the memory is full so is everybody else's ({@link Key#least}). When the service stops, what
 * waits is written; when its process is killed, that is lost: the numbers of a plugin's calls of at most the last
 * {@link #READ_WINDOW}. A row with a call id is written once. A counted one is written again when the database took it and its answer
 * got lost, so its number can be too high.
 *
 * What happens to a plugin without a call (it is started with the service, its cleanup fails) is in the runtime log
 * ({@link PluginLogs}).
 */
@Component
public class PluginAudit {
    /** Identical reads that succeed, and refusals of what a page polls, become one row in this time. */
    static final Duration READ_WINDOW = Duration.ofMinutes(10);
    /** Identical changes and failures of a plugin become one row in this time. */
    static final Duration CHANGE_WINDOW = Duration.ofMinutes(1);
    /** How long the rows wait after the database refused them. */
    static final Duration RETRY_AFTER = Duration.ofSeconds(30);
    /** From when on a call of a plugin that has not ended is written down all the same. */
    static final Duration LONG_CALL = Duration.ofMinutes(5);
    /** The most rows that wait in memory; beyond that, calls are told apart only by what they did and how they ended. */
    static final int MAX_PENDING = 2000;
    /** How many rows one caller can cause in a minute; beyond that, calls that differ only in what they were about share one. */
    static final int ROWS_PER_MINUTE = 100;
    static final String MANY = "*";
    private static final int BATCH = 200;
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(15);
    /** How long a reader waits for what is not written yet. */
    private static final Duration READER_PATIENCE = Duration.ofSeconds(3);
    /** How many rows the database deletes at once ({@code prune_plugin_audit}). */
    private static final long PRUNE_BATCH = 10_000;
    private static final Logger LOG = LoggerFactory.getLogger("tech.starryapi.plugins.audit");

    /** What makes two calls the same line. A call with an id of its own is like no other. */
    private record Key(PluginAuditEntry.Source source, String callId, String plugin, String actor, String actorName, String clientAddress,
                       PluginAuditEntry.Action action, String operation, String target, Outcome outcome, Integer status, String errorCode,
                       String detail) {
        static Key of(PluginAuditEntry entry) {
            return new Key(entry.source(), entry.callId(), entry.pluginId(), entry.actor(), entry.actorName(), entry.clientAddress(),
                entry.action(), entry.operation(), entry.target(), entry.outcome(), entry.status(), entry.errorCode(), entry.detail());
        }

        /**
         * The line for calls of many targets, or, for the management API, on many plugins and from many addresses. Everything the
         * caller can choose is out of it, so there are few of these for each caller, whatever the caller does.
         */
        Key many() {
            boolean byPlugin = source == PluginAuditEntry.Source.PLUGIN;
            return new Key(source, null, byPlugin ? plugin : MANY, actor, actorName, byPlugin ? "" : MANY, action, operation,
                byPlugin ? MANY : "", outcome, status, errorCode, "");
        }

        /** The line for calls of anybody. */
        Key least() {
            boolean byPlugin = source == PluginAuditEntry.Source.PLUGIN;
            return new Key(source, null, MANY, MANY, MANY, byPlugin ? "" : MANY, action, "", byPlugin ? MANY : "", outcome, null, "", "");
        }
    }

    private static final class Pending {
        private final Instant firstAt;
        private final Duration window;
        private Instant due;
        private Instant at;
        private long calls;
        private long durationMs;
        private long maxDurationMs;

        Pending(PluginAuditEntry entry, Duration window, Instant due) {
            firstAt = entry.firstAt();
            this.window = window;
            this.due = due;
            add(entry);
        }

        void add(PluginAuditEntry entry) {
            at = at == null || entry.at().isAfter(at) ? entry.at() : at;
            calls += entry.calls();
            durationMs += entry.durationMs();
            maxDurationMs = Math.max(maxDurationMs, entry.maxDurationMs());
        }

        PluginAuditEntry entry(Key key) {
            return new PluginAuditEntry(key.source(), key.callId(), key.plugin(), key.actor(), key.actorName(), key.clientAddress(),
                key.action(), key.operation(), key.target(), key.outcome(), key.status(), key.errorCode(), key.detail(), calls,
                durationMs, maxDurationMs, firstAt, at);
        }
    }

    private static final class Minute {
        private final Instant since;
        private int count;

        Minute(Instant since) { this.since = since; }

        boolean isOver(Instant now) { return !since.plusSeconds(60).isAfter(now); }
    }

    private final PluginStore store;
    private final PluginLogs logs;
    private final SystemMaintenanceTaskGate maintenance;
    private final Clock clock;
    /** The sessions the host gave to plugins, by token: a call with one of them is the plugin's and not Root's. */
    private final Map<String, String> pluginSessions = new ConcurrentHashMap<>();
    /** The calls of plugins that have not ended. */
    private final Set<PluginApiObserver.Call> open = ConcurrentHashMap.newKeySet();
    /** The ids of the changes that are written down and have not ended. */
    private final Set<String> changing = ConcurrentHashMap.newKeySet();
    /** What is not written yet. This map, the three below and what follows them are guarded by {@code this}. */
    private final Map<Key, Pending> pending = new LinkedHashMap<>();
    /** Until when the next row of a line that was written waits, to be counted together with what comes meanwhile. */
    private final Map<Key, Instant> waiting = new HashMap<>();
    private final Map<String, Minute> minutes = new HashMap<>();
    /** The changes each caller was let make in the last minute, where that is limited. */
    private final Map<String, Minute> changes = new HashMap<>();
    /** The write that is under way, or null: it goes on whoever waits for it, and ends by itself. */
    private Mono<Void> writing;
    private Map<Key, Pending> beingWritten = Map.of();
    private boolean full;
    private boolean failing;
    private Instant lastFlushForReader = Instant.EPOCH;

    @Autowired
    public PluginAudit(PluginStore store, PluginLogs logs, SystemMaintenanceTaskGate maintenance) {
        this(store, logs, maintenance, Clock.systemUTC());
    }

    PluginAudit(PluginStore store, PluginLogs logs, SystemMaintenanceTaskGate maintenance, Clock clock) {
        this.store = store;
        this.logs = logs;
        this.maintenance = maintenance;
        this.clock = clock;
    }

    // ---- calls of the management API ----

    /**
     * Begins a call of the management API: the caller is an administrator, or is refused. A refusal is written down when the caller has
     * signed in ({@link PluginApiCall#refused}). Without a session there is nobody to name, and nothing is kept.
     */
    PluginApiCall begin(AdminAuth auth, ServerWebExchange exchange, PluginAuditEntry.Action action, String plugin) {
        // Asked first: once the plugin's session has ended nobody knows whose it was, and a call it had let in would be Root's.
        String through = pluginOf(auth.presentedToken(exchange));
        try {
            return PluginApiCall.of(exchange, action, plugin, auth.verifyAdmin(exchange), through);
        } catch (ApiException refusal) {
            if (refusal.getStatus() == HttpStatus.FORBIDDEN) {
                count(PluginApiCall.refused(exchange, action, auth.verifyAllowFirstLogin(exchange), through), refusal);
            }
            throw refusal;
        }
    }

    /**
     * A call that changes something or runs code of a plugin. Whether it can run is settled first ({@code authorization} fails when
     * not, and such calls are counted together); then the call is written down, runs, and is written down with its result before the
     * caller gets it.
     *
     * <p>Once begun it runs to its end whatever the caller does: a browser tab that is closed must not leave a plugin half
     * started, nor a line without a result.
     */
    <T> Mono<T> change(PluginApiCall call, Mono<?> authorization, Supplier<Mono<T>> work) {
        return authorized(call, authorization)
            .then(Mono.defer(() -> {
                changing.add(call.id());
                return store.append(List.of(call.requested())).timeout(WRITE_TIMEOUT).onErrorResume(failure -> {
                    ApiException refusal = unavailable(call, failure);
                    // It can have been written all the same, and only the answer got lost: this is then its result.
                    collect(call.result(PluginApiCall.Result.of(refusal)), CHANGE_WINDOW);
                    return Mono.error(refusal);
                }).then(Mono.defer(() -> recorded(call, work))).doFinally(signal -> changing.remove(call.id()));
            }))
            .cache();
    }

    /**
     * What {@code read} finds in the audit, with every row that has no result yet saying whether its call is still running. When it is
     * not, the service went down in the middle of it, and nobody knows how it ended.
     */
    Mono<List<PluginDtos.Audit>> withRunning(Supplier<Mono<List<PluginDtos.Audit>>> read) {
        return Mono.defer(() -> {
            // By the time the rows are here a call can have ended that had not when they were read, and one that began later is not known.
            Instant asked = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            Set<String> running = unfinished();
            return read.get().map(rows -> rows.stream().map(row -> row.outcome().equals(Outcome.REQUESTED.name()) && row.callId() != null
                ? row.withRunning(running.contains(row.callId()) || !row.at().isBefore(asked)) : row).toList());
        });
    }

    /** The ids of the calls that are running, or have ended and wait for their result to be written. */
    private Set<String> unfinished() {
        // In the order a call goes through them, so none is missed while it goes from one to the next.
        Set<String> ids = new HashSet<>(changing);
        for (var call : open) if (call.id() != null) ids.add(call.id());
        synchronized (this) {
            for (var rows : List.of(pending, beingWritten)) {
                for (Key key : rows.keySet()) if (key.callId() != null) ids.add(key.callId());
            }
        }
        return ids;
    }

    /**
     * Fails when the caller has been let make {@code limit} changes in this minute already. For calls that are not Root's alone: each
     * is two rows, and an administrator could otherwise fill the audit with them.
     */
    Mono<Void> atMost(int limit, PluginApiCall call) {
        return Mono.defer(() -> {
            synchronized (this) {
                if (minute(changes, call.action() + " " + call.actor(), clock.instant()) <= limit) return Mono.empty();
            }
            return Mono.error(PluginSecurityService.error(HttpStatus.TOO_MANY_REQUESTS, "PLUGIN_TOO_MANY_CHANGES",
                "一分钟内的修改太多，请稍后再试"));
        });
    }

    /** A read that is worth a line each time, such as a plugin's configuration. What can not be written down is not answered. */
    <T> Mono<T> read(PluginApiCall call, Mono<?> authorization, Supplier<Mono<T>> work) {
        return authorized(call, authorization).then(Mono.defer(work)
            .onErrorResume(failure -> settle(call, PluginApiCall.Result.of(failure)).then(Mono.error(failure)))
            .flatMap(result -> {
                var entry = call.succeeded();
                return store.append(List.of(entry)).timeout(WRITE_TIMEOUT).onErrorMap(failure -> unavailable(call, failure))
                    .then(Mono.fromSupplier(() -> {
                        announce(entry);
                        return result;
                    }));
            }));
    }

    /**
     * A read that a page repeats: written when it is refused, and also when it fails if it {@code runsPlugin} code, identical ones
     * counted together. What runs code of a plugin runs to its end like a change, so that how it ended is known when the caller has
     * left.
     */
    <T> Mono<T> poll(PluginApiCall call, Mono<?> authorization, boolean runsPlugin, Supplier<Mono<T>> work) {
        Mono<T> read = authorized(call, authorization).then(Mono.defer(() -> Mono.defer(work).doOnError(failure -> {
            if (runsPlugin || PluginApiCall.Result.of(failure).outcome() == Outcome.DENIED) count(call, failure);
        })));
        return runsPlugin ? read.cache() : read;
    }

    /** A call that did not run, or was a read: counted together with the others like it. */
    void count(PluginApiCall call, Throwable failure) {
        collect(call.result(PluginApiCall.Result.of(failure)).countable(), READ_WINDOW);
    }

    private ApiException unavailable(PluginApiCall call, Throwable failure) {
        logs.failure("", "AUDIT_WRITE_FAILED", Map.of("action", call.action()), failure);
        return PluginSecurityService.error(HttpStatus.SERVICE_UNAVAILABLE, "PLUGIN_AUDIT_UNAVAILABLE",
            "操作审计写不进数据库，这次操作没有执行；请检查数据库后重试");
    }

    private Mono<Void> authorized(PluginApiCall call, Mono<?> authorization) {
        return authorization.then().doOnError(refusal -> count(call, refusal));
    }

    private <T> Mono<T> recorded(PluginApiCall call, Supplier<Mono<T>> work) {
        return Mono.defer(work).map(Optional::of).defaultIfEmpty(Optional.empty())
            .onErrorResume(failure -> settle(call, PluginApiCall.Result.of(failure)).then(Mono.error(failure)))
            .flatMap(result -> settle(call, PluginApiCall.Result.SUCCEEDED).then(Mono.justOrEmpty(result)));
    }

    /** Writes the result. When that fails the call has happened all the same, so its caller is told what it did and not of the audit. */
    private Mono<Void> settle(PluginApiCall call, PluginApiCall.Result result) {
        return Mono.defer(() -> {
            var entry = call.result(result);
            announce(entry);
            if (call.isRecorded() && result.outcome() == Outcome.SUCCEEDED) return Mono.empty();
            return store.append(List.of(entry)).timeout(WRITE_TIMEOUT).onErrorResume(failure -> {
                logs.failure("", "AUDIT_WRITE_FAILED", Map.of("action", entry.action(), "outcome", entry.outcome()), failure);
                // Collected like the rest, so it is written when the database is back.
                collect(entry, CHANGE_WINDOW);
                return Mono.empty();
            });
        });
    }

    /**
     * The server log has the management calls too, for whoever collects logs outside of the database. Of those that are counted
     * together it has the first of each row.
     */
    private static void announce(PluginAuditEntry entry) {
        if (!LOG.isInfoEnabled()) return;
        StringJoiner line = new StringJoiner(" ");
        if (!entry.pluginId().isEmpty()) line.add("plugin=" + PluginLogs.quoted(entry.pluginId()));
        line.add("action=" + entry.action()).add("operation=" + PluginLogs.quoted(entry.operation())).add("outcome=" + entry.outcome());
        if (entry.status() != null) line.add("status=" + entry.status());
        if (!entry.errorCode().isEmpty()) line.add("code=" + PluginLogs.quoted(entry.errorCode()));
        line.add("actor=" + PluginLogs.quoted(entry.actor()));
        if (!entry.clientAddress().isEmpty()) line.add("client=" + PluginLogs.quoted(entry.clientAddress()));
        line.add("duration_ms=" + entry.durationMs());
        if (entry.callId() != null) line.add("call=" + entry.callId());
        if (!entry.detail().isEmpty()) line.add(entry.detail());
        LOG.info("{}", line);
    }

    // ---- calls of plugins ----

    void sessionOpened(String token, String plugin) { pluginSessions.put(token, plugin); }
    void sessionClosed(String token) { pluginSessions.remove(token); }

    /** The plugin whose session {@code token} is, or null. */
    String pluginOf(String token) { return token == null ? null : pluginSessions.get(token); }

    /** A call a plugin made to the host API. Returns at once; {@code change} is whether the call can have changed something. */
    void plugin(PluginAuditEntry entry, boolean change) {
        collect(entry, change || entry.outcome() != Outcome.SUCCEEDED ? CHANGE_WINDOW : READ_WINDOW);
    }

    void opened(PluginApiObserver.Call call) { open.add(call); }
    void closed(PluginApiObserver.Call call) { open.remove(call); }

    /** Writes down what has been running for {@code age} and is not written down yet: a plugin can keep a call open for as long as it likes. */
    void announceOpenCalls(Duration age) {
        for (var call : open) {
            if (call.isAnnounced() || call.age().compareTo(age) < 0) continue;
            synchronized (this) {
                // Another time, when there are too many of them. They are counted apart from the calls that end.
                if (minute(minutes, "open " + call.actor(), clock.instant()) > ROWS_PER_MINUTE) continue;
            }
            PluginAuditEntry entry = call.announce();
            if (entry != null) collect(entry, CHANGE_WINDOW);
        }
    }

    private void collect(PluginAuditEntry collected, Duration window) {
        PluginAuditEntry entry = collected;
        boolean first;
        boolean overflow = false;
        synchronized (this) {
            Instant now = clock.instant();
            // A row with a call id belongs to one that is written already, and is counted with others only when nothing else is left.
            if (entry.callId() != null && pending.size() >= 2 * MAX_PENDING) entry = entry.countable();
            Key key = Key.of(entry);
            if (entry.callId() == null && !pending.containsKey(key)) {
                if (minute(minutes, entry.actor(), now) > ROWS_PER_MINUTE) key = key.many();
                if (pending.size() >= MAX_PENDING && !pending.containsKey(key)) {
                    key = key.least();
                    overflow = !full;
                    full = true;
                }
            }
            Pending same = pending.get(key);
            first = same == null;
            if (first) pending.put(key, new Pending(entry, window, waiting.getOrDefault(key, now)));
            else same.add(entry);
        }
        if (first && entry.callId() == null && entry.source() == PluginAuditEntry.Source.MANAGEMENT) announce(entry);
        if (overflow) logs.host("", PluginContext.Level.WARN, "AUDIT_BUFFER_FULL", "", Map.of("rows", MAX_PENDING));
    }

    /** Counts {@code who} in this minute, and says how often that makes. */
    private static int minute(Map<String, Minute> minutes, String who, Instant now) {
        Minute minute = minutes.get(who);
        if (minute == null || minute.isOver(now)) minutes.put(who, minute = new Minute(now));
        return ++minute.count;
    }

    /** Writes what is due. */
    @Scheduled(fixedDelay = 5_000)
    public void flush() {
        announceOpenCalls(LONG_CALL);
        flush(false).subscribe(ignored -> {}, failure -> logs.failure("", "AUDIT_WRITE_FAILED", failure));
    }

    /**
     * Has everything written that was collected so far before somebody reads the audit. What is being written anyway is waited for
     * each time; that the rest is written before its time happens once a minute at most.
     */
    Mono<Void> flushForReader() {
        return Mono.defer(() -> {
            Mono<Void> underWay = underWay();
            return (underWay == null ? Mono.<Void>empty() : underWay).then(Mono.defer(() -> {
                synchronized (this) {
                    if (lastFlushForReader.plusSeconds(60).isAfter(clock.instant())) return Mono.empty();
                }
                return flushAll();
            }));
        }).timeout(READER_PATIENCE).onErrorComplete();
    }

    /** One batch after the other, for as long as they are taken. */
    private Mono<Void> flushAll() {
        int before = unwritten();
        return before == 0 ? Mono.empty() : flush(true).then(Mono.defer(() -> unwritten() < before ? flushAll() : Mono.empty()));
    }

    private synchronized Mono<Void> underWay() { return writing; }

    private Mono<Void> flush(boolean all) {
        // Nothing is taken out while the database is in maintenance: the gate then completes without running this.
        return maintenance.whenOperational(() -> {
            synchronized (this) {
                if (writing != null) return writing;
                Map<Key, Pending> batch = take(all);
                if (batch.isEmpty()) return Mono.empty();
                List<PluginAuditEntry> rows = new ArrayList<>();
                batch.forEach((key, line) -> rows.add(line.entry(key)));
                beingWritten = batch;
                // Cached, so it is written once and to the end, however many wait for it and when they leave.
                return writing = Mono.defer(() -> store.append(rows)).timeout(WRITE_TIMEOUT)
                    .doOnSuccess(ignored -> written())
                    .onErrorResume(failure -> {
                        putBack(batch, failure);
                        return Mono.empty();
                    }).cache();
            }
        });
    }

    private Map<Key, Pending> take(boolean all) {
        Instant now = clock.instant();
        waiting.values().removeIf(until -> !until.isAfter(now));
        minutes.values().removeIf(minute -> minute.isOver(now));
        changes.values().removeIf(minute -> minute.isOver(now));
        Map<Key, Pending> batch = new LinkedHashMap<>();
        for (var lines = pending.entrySet().iterator(); lines.hasNext() && batch.size() < BATCH;) {
            var line = lines.next();
            if (!all && line.getValue().due.isAfter(now)) continue;
            batch.put(line.getKey(), line.getValue());
            if (line.getKey().callId() == null) waiting.put(line.getKey(), now.plus(line.getValue().window));
            lines.remove();
        }
        if (all && !batch.isEmpty()) lastFlushForReader = now;
        return batch;
    }

    private synchronized void written() {
        writing = null;
        beingWritten = Map.of();
        failing = false;
        full = full && pending.size() >= MAX_PENDING;
    }

    private void putBack(Map<Key, Pending> batch, Throwable failure) {
        boolean first;
        int unwritten;
        synchronized (this) {
            writing = null;
            beingWritten = Map.of();
            Instant retry = clock.instant().plus(RETRY_AFTER);
            batch.forEach((key, line) -> {
                Pending newer = pending.get(key);
                if (newer != null) line.add(newer.entry(key));
                line.due = retry;
                pending.put(key, line);
            });
            first = !failing;
            failing = true;
            unwritten = pending.size();
        }
        if (first) logs.failure("", "AUDIT_WRITE_FAILED", Map.of("rows", unwritten), failure);
    }

    @Scheduled(fixedDelay = 3_600_000)
    public void prune() {
        // As long as there is a whole batch of them, and not without end.
        maintenance.whenOperational(store::prune).defaultIfEmpty(0L).repeat(99).takeWhile(deleted -> deleted >= PRUNE_BATCH)
            .subscribe(ignored -> {}, failure -> logs.failure("", "AUDIT_PRUNE_FAILED", failure));
    }

    /** The plugins have been stopped by now ({@link PluginRuntime} is closed before what it uses): what they did last is written. */
    @PreDestroy
    void close() {
        try {
            long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < end) {
                Mono<Void> underWay = underWay();
                if (underWay != null) {
                    underWay.block(Duration.ofNanos(Math.max(1, end - System.nanoTime())));
                    continue;
                }
                int before = unwritten();
                if (before == 0) return;
                flush(true).block(Duration.ofSeconds(5));
                // The database refuses, or is in maintenance: trying again right away changes nothing.
                if (unwritten() >= before) break;
            }
            int left = unwritten();
            if (left > 0) logs.host("", PluginContext.Level.WARN, "AUDIT_CALLS_DROPPED", "", Map.of("rows", left, "at", "shutdown"));
        } catch (RuntimeException failure) {
            logs.failure("", "AUDIT_WRITE_FAILED", Map.of("rows", unwritten(), "at", "shutdown"), failure);
        }
    }

    synchronized int unwritten() { return pending.size() + beingWritten.size(); }
}
