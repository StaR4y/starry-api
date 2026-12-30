package tech.starryapi.plugin;

import io.r2dbc.spi.Row;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Repository
public class PluginStore {
    private final DatabaseClient db;
    private final TransactionalOperator tx;

    public PluginStore(DatabaseClient db) {
        this.db = db;
        this.tx = TransactionalOperator.create(new R2dbcTransactionManager(db.getConnectionFactory()));
    }

    public record SecurityState(boolean enabled, String challengeId, String codeHash, String codeSalt,
                                String sessionHash, String identityHash, Instant expiresAt,
                                Instant sentAt, boolean delivered, int failures, Instant lockedUntil) {}
    public record Installed(String id, String version, String provider, String description,
                            String sha256, long size, boolean autoStart, String config, Instant installedAt) {}

    public Mono<SecurityState> security() { return state(false); }

    private Mono<SecurityState> state(boolean lock) {
        return db.sql("SELECT * FROM plugin_security_state WHERE id = 1" + (lock ? " FOR UPDATE" : ""))
            .map((r, m) -> new SecurityState(Boolean.TRUE.equals(r.get("developer_enabled", Boolean.class)),
                r.get("challenge_id", String.class), r.get("code_hash", String.class), r.get("code_salt", String.class),
                r.get("session_hash", String.class), r.get("identity_hash", String.class), instant(r, "expires_at"),
                instant(r, "sent_at"), Boolean.TRUE.equals(r.get("delivered", Boolean.class)),
                r.get("failures", Integer.class), instant(r, "locked_until")))
            .one().switchIfEmpty(Mono.error(() -> new IllegalStateException("Plugin security state is missing")));
    }

    public <T> Mono<T> locked(Function<SecurityState, Mono<T>> action) {
        return state(true).flatMap(action).as(tx::transactional);
    }

    public Mono<Void> challenge(String id, String hash, String salt, String session, String identity, Instant expires) {
        return db.sql("""
            UPDATE plugin_security_state SET challenge_id=:id, code_hash=:hash, code_salt=:salt,
            session_hash=:session, identity_hash=:identity, expires_at=:expires, sent_at=CURRENT_TIMESTAMP,
            delivered=FALSE, updated_at=CURRENT_TIMESTAMP WHERE id=1
            """).bind("id", id).bind("hash", hash).bind("salt", salt).bind("session", session)
            .bind("identity", identity).bind("expires", expires).fetch().rowsUpdated().then();
    }

    public Mono<Void> delivered(String id, boolean delivered) {
        return db.sql("UPDATE plugin_security_state SET delivered=:delivered WHERE id=1 AND challenge_id=:id")
            .bind("id", id).bind("delivered", delivered).fetch().rowsUpdated().then();
    }

    public Mono<Void> failure(int previousFailures, Instant now) {
        int failures = previousFailures + 1;
        return db.sql("""
            UPDATE plugin_security_state SET failures=:failures, locked_until=:until,
            delivered=CASE WHEN :failures >= 5 THEN FALSE ELSE delivered END WHERE id=1
            """).bind("failures", failures).bind("until", failures >= 5 ? now.plusSeconds(900) : now)
            .fetch().rowsUpdated().then();
    }

    public Mono<Void> mode(boolean enabled) {
        return db.sql("""
            UPDATE plugin_security_state SET developer_enabled=:enabled, challenge_id=NULL, code_hash=NULL,
            code_salt=NULL, session_hash=NULL, identity_hash=NULL, expires_at=NULL, delivered=FALSE,
            failures=CASE WHEN :enabled THEN 0 ELSE failures END,
            locked_until=CASE WHEN :enabled THEN NULL ELSE locked_until END, updated_at=CURRENT_TIMESTAMP WHERE id=1
            """).bind("enabled", enabled).fetch().rowsUpdated().then();
    }

    public Flux<Installed> installed() {
        return db.sql("SELECT * FROM installed_plugins ORDER BY plugin_id").map((r, m) -> new Installed(
            r.get("plugin_id", String.class), r.get("version", String.class), r.get("provider", String.class),
            r.get("description", String.class), r.get("sha256", String.class), r.get("size_bytes", Long.class),
            Boolean.TRUE.equals(r.get("auto_start", Boolean.class)), r.get("config_json", String.class),
            instant(r, "installed_at"))).all();
    }

    public Mono<Void> save(Installed p) {
        return db.sql("""
            INSERT INTO installed_plugins(plugin_id,version,provider,description,sha256,size_bytes)
            VALUES(:id,:version,:provider,:description,:sha,:size)
            ON CONFLICT(plugin_id) DO UPDATE SET version=:version,provider=:provider,description=:description,
            sha256=:sha,size_bytes=:size,auto_start=FALSE,installed_at=CURRENT_TIMESTAMP
            """).bind("id", p.id()).bind("version", p.version()).bind("provider", p.provider())
            .bind("description", p.description()).bind("sha", p.sha256()).bind("size", p.size()).fetch().rowsUpdated().then();
    }

    /**
     * Whether the plugin starts with the service. That it does is written only while developer mode is on: turning that off has
     * cleared it for all of them, and one that was just starting must not put it back.
     */
    public Mono<Void> autoStart(String id, boolean enabled) {
        Mono<Long> write = db.sql("UPDATE installed_plugins SET auto_start=:enabled WHERE plugin_id=:id")
            .bind("id", id).bind("enabled", enabled).fetch().rowsUpdated();
        return enabled ? locked(state -> state.enabled() ? write : Mono.empty()).then() : write.then();
    }

    public Mono<Void> stopAll() {
        return db.sql("UPDATE installed_plugins SET auto_start=FALSE").fetch().rowsUpdated().then();
    }

    public Mono<Void> config(String id, String json) {
        return db.sql("UPDATE installed_plugins SET config_json=:json WHERE plugin_id=:id")
            .bind("json", json).bind("id", id).fetch().rowsUpdated().then();
    }

    public Mono<Void> remove(String id) {
        return db.sql("DELETE FROM installed_plugins WHERE plugin_id=:id").bind("id", id).fetch().rowsUpdated().then();
    }

    /**
     * Appends rows to the audit: all of them, or none when one fails. A row with a call id that is there already is left alone, so one
     * can be written again when nobody knows whether it was.
     */
    Mono<Void> append(List<PluginAuditEntry> rows) {
        if (rows.size() == 1) return append(rows.getFirst());
        return Flux.fromIterable(rows).concatMap(this::append).then().as(tx::transactional);
    }

    private Mono<Void> append(PluginAuditEntry row) {
        var insert = db.sql("""
            INSERT INTO plugin_audit(occurred_at,source,call_id,plugin_id,actor,actor_name,client_address,action,operation,target,
                outcome,status,error_code,detail,calls,duration_ms,max_duration_ms,first_at)
            VALUES(:at,:source,:call,:plugin,:actor,:name,:address,:action,:operation,:target,
                :outcome,:status,:code,:detail,:calls,:duration,:longest,:first)
            ON CONFLICT (call_id, outcome) WHERE call_id IS NOT NULL DO NOTHING
            """).bind("at", row.at()).bind("source", row.source().name()).bind("plugin", row.pluginId())
            .bind("actor", row.actor()).bind("name", row.actorName()).bind("address", row.clientAddress())
            .bind("action", row.action().name()).bind("operation", row.operation()).bind("target", row.target())
            .bind("outcome", row.outcome().name()).bind("code", row.errorCode()).bind("detail", row.detail())
            .bind("calls", row.calls()).bind("duration", row.durationMs()).bind("longest", row.maxDurationMs())
            .bind("first", row.firstAt());
        insert = row.callId() == null ? insert.bindNull("call", String.class) : insert.bind("call", row.callId());
        insert = row.status() == null ? insert.bindNull("status", Integer.class) : insert.bind("status", row.status());
        return insert.fetch().rowsUpdated().then();
    }

    /**
     * What to list; empty text means any.
     *
     * @param before only rows with a smaller id: the id of the last row of the page before, or 0 for the first page
     * @param outcomes separated by commas
     * @param text part of the API, the target, the caller, the plugin, the code or the detail, in any case
     * @param actions separated by commas: rows with one of these are listed, too, when {@code text} is not in them. The console names
     *     the actions in the reader's language, and so finds what they are called there.
     */
    record AuditQuery(String plugin, long before, String source, String outcomes, String text, String actions, int limit) {}

    /**
     * The newest rows first. The row that was written before a call ran is left out once the one with its result is there, so a call
     * is one line, and one that still says REQUESTED is running or was cut off.
     */
    Flux<PluginDtos.Audit> audits(AuditQuery query) {
        return db.sql("""
            SELECT * FROM plugin_audit a
            WHERE (:plugin='' OR a.plugin_id=:plugin) AND (:before=0 OR a.id<:before)
              AND (:source='' OR a.source=:source)
              AND (:outcomes='' OR a.outcome = ANY(string_to_array(:outcomes, ',')))
              AND ((:text='' AND :actions='') OR a.action = ANY(string_to_array(:actions, ','))
                   OR (:text<>'' AND position(lower(:text) IN lower(concat_ws(' ', a.operation, a.target, a.action, a.plugin_id,
                       a.actor, a.actor_name, a.client_address, a.error_code, a.detail))) > 0))
              AND NOT (a.outcome='REQUESTED' AND a.call_id IS NOT NULL
                   AND EXISTS (SELECT 1 FROM plugin_audit r WHERE r.call_id=a.call_id AND r.outcome<>'REQUESTED'))
            ORDER BY a.id DESC LIMIT :limit
            """).bind("plugin", query.plugin()).bind("before", query.before()).bind("source", query.source())
            .bind("outcomes", query.outcomes()).bind("text", query.text()).bind("actions", query.actions()).bind("limit", query.limit())
            .map((r, m) -> new PluginDtos.Audit(
                r.get("id", Long.class), instant(r, "occurred_at"), r.get("plugin_id", String.class),
                r.get("actor", String.class), r.get("action", String.class), r.get("outcome", String.class),
                r.get("detail", String.class), r.get("source", String.class), r.get("call_id", String.class),
                r.get("actor_name", String.class), r.get("client_address", String.class), r.get("operation", String.class),
                r.get("target", String.class), r.get("status", Integer.class), r.get("error_code", String.class),
                r.get("calls", Long.class), r.get("duration_ms", Long.class), r.get("max_duration_ms", Long.class),
                instant(r, "first_at"), null)).all();
    }

    private record Usage(String source, String plugin, long calls, long denied, long failed) {}

    /** How many calls there were since {@code since}. A call that has no result yet is not counted. */
    Mono<PluginDtos.AuditSummary> usage(Instant since) {
        return db.sql("""
            SELECT source, plugin_id, SUM(calls)::BIGINT AS calls,
                COALESCE(SUM(calls) FILTER (WHERE outcome='DENIED'), 0)::BIGINT AS denied,
                COALESCE(SUM(calls) FILTER (WHERE outcome IN ('FAILED','TIMEOUT')), 0)::BIGINT AS failed
            FROM plugin_audit WHERE occurred_at >= :since AND source<>'LEGACY' AND outcome<>'REQUESTED'
            GROUP BY source, plugin_id ORDER BY plugin_id
            """).bind("since", since).map((r, m) -> new Usage(r.get("source", String.class), r.get("plugin_id", String.class),
                r.get("calls", Long.class), r.get("denied", Long.class), r.get("failed", Long.class))).all().collectList()
            .map(rows -> new PluginDtos.AuditSummary(since, usage(rows, "MANAGEMENT"), usage(rows, "PLUGIN"),
                rows.stream().filter(row -> row.source().equals("PLUGIN"))
                    .map(row -> new PluginDtos.PluginUsage(row.plugin(), row.calls(), row.denied(), row.failed())).toList()));
    }

    private static PluginDtos.ApiUsage usage(List<Usage> rows, String source) {
        long calls = 0, denied = 0, failed = 0;
        for (var row : rows) {
            if (!row.source().equals(source)) continue;
            calls += row.calls();
            denied += row.denied();
            failed += row.failed();
        }
        return new PluginDtos.ApiUsage(calls, denied, failed);
    }

    /** Deletes rows of the audit that are too old, as many as the database deletes at once, and says how many. */
    Mono<Long> prune() {
        return db.sql("SELECT starry_api.prune_plugin_audit() AS deleted").map((row, meta) -> row.get("deleted", Long.class)).one();
    }

    private static Instant instant(Row row, String name) { return row.get(name, Instant.class); }
}
