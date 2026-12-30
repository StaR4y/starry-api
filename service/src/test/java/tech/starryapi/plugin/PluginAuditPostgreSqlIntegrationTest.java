package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.plugin.PluginAuditEntry.Source;
import tech.starryapi.postgresql.PostgreSqlIntegrationTestSupport;

/** The audit of the plugin API as the application's own database role writes and reads it, and what V34 does to an older table. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.main.lazy-initialization=true", "spring.jmx.enabled=false", "starry.stats.aggregation-enabled=false"
})
class PluginAuditPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    @Autowired DatabaseClient db;
    @Autowired PluginStore store;

    @BeforeEach void empty() { executeAsDatabaseOwner("DELETE FROM starry_api.plugin_audit"); }

    private static PluginAuditEntry entry(Source source, String call, String plugin, Action action, String target, Outcome outcome, long calls, Instant at) {
        String actor = source == Source.PLUGIN ? "plugin:" + plugin : "root-id";
        return new PluginAuditEntry(source, call, plugin, actor, "Root Name", "203.0.113.7 via 10.0.0.1", action, "GET /admin/things/{id}", target, outcome,
            outcome == Outcome.REQUESTED ? null : 200, outcome == Outcome.FAILED ? "BROKEN" : "", "note=\"50% of it\"", calls, 120, 80, at.minusSeconds(5), at);
    }

    private List<PluginDtos.Audit> list(String plugin, String source, String outcomes, String text) {
        return store.audits(new PluginStore.AuditQuery(plugin, 0, source, outcomes, text, "", 100)).collectList().block();
    }

    private List<PluginDtos.Audit> list() { return list("", "", "", ""); }

    @Test void aRowComesBackAsItWasWritten() {
        store.append(List.of(entry(Source.PLUGIN, null, "sample", Action.EGRESS, "GET https://a.test", Outcome.SUCCEEDED, 7, NOW))).block();
        assertThat(list()).singleElement().satisfies(row -> {
            assertThat(row).usingRecursiveComparison().ignoringFields("id").isEqualTo(new PluginDtos.Audit(0, NOW, "sample", "plugin:sample", "EGRESS",
                "SUCCEEDED", "note=\"50% of it\"", "PLUGIN", null, "Root Name", "203.0.113.7 via 10.0.0.1", "GET /admin/things/{id}", "GET https://a.test", 200,
                "", 7, 120, 80, NOW.minusSeconds(5), null));
        });
    }

    /** The first line of a call says it was asked for; once there is a result it has nothing to add. */
    @Test void aCallIsOneLineAndOneWithoutAResultStillShows() {
        store.append(List.of(entry(Source.MANAGEMENT, "call-1", "a", Action.START, "", Outcome.REQUESTED, 1, NOW))).block();
        assertThat(list()).extracting(PluginDtos.Audit::outcome).containsExactly("REQUESTED");
        store.append(List.of(entry(Source.MANAGEMENT, "call-1", "a", Action.START, "", Outcome.FAILED, 1, NOW))).block();
        store.append(List.of(entry(Source.MANAGEMENT, "call-2", "b", Action.STOP, "", Outcome.REQUESTED, 1, NOW))).block();
        assertThat(list()).extracting(PluginDtos.Audit::callId, PluginDtos.Audit::outcome).containsExactly(tuple("call-2", "REQUESTED"), tuple("call-1", "FAILED"));
        assertThat(list("", "", "REQUESTED", "")).extracting(PluginDtos.Audit::callId).as("what never ended").containsExactly("call-2");
        assertThat(list("a", "", "", "")).as("also when an upload is filed under its plugin only at the end").hasSize(1);
    }

    @Test void itIsFilteredAndPaged() {
        store.append(List.of(
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "GET https://one.test", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.PLUGIN, null, "beta", Action.HTTP_REQUEST, "/admin/Accounts", Outcome.DENIED, 1, NOW),
            entry(Source.MANAGEMENT, "call-1", "alpha", Action.CONFIGURE, "", Outcome.FAILED, 1, NOW),
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "under_score", Outcome.TIMEOUT, 1, NOW))).block();
        assertThat(list("alpha", "", "", "")).hasSize(3);
        assertThat(list("", "PLUGIN", "", "")).hasSize(3);
        assertThat(list("", "", "DENIED,FAILED,TIMEOUT", "")).extracting(PluginDtos.Audit::outcome).containsExactly("TIMEOUT", "FAILED", "DENIED");
        assertThat(list("alpha", "PLUGIN", "TIMEOUT", "score")).hasSize(1);
        assertThat(list("", "", "", "ACCOUNTS")).as("in any case").extracting(PluginDtos.Audit::pluginId).containsExactly("beta");
        assertThat(list("", "", "", "root name")).as("the caller").hasSize(4);
        assertThat(list("", "", "", "broken")).as("the code").hasSize(1);
        assertThat(list("", "", "", "egress")).as("the action").hasSize(2);
        assertThat(list("", "", "", "50%")).as("a sign that means something in a pattern is only itself").hasSize(4);
        assertThat(list("", "", "", "50_")).isEmpty();
        assertThat(list("", "", "", "r_s")).hasSize(1);
        assertThat(list("", "", "", "' OR '1'='1")).isEmpty();
        assertThat(list("nobody", "", "", "")).isEmpty();
        assertThat(list("", "", "NO_SUCH", "")).isEmpty();

        var first = store.audits(new PluginStore.AuditQuery("", 0, "", "", "", "", 3)).collectList().block();
        assertThat(first).hasSize(3);
        assertThat(store.audits(new PluginStore.AuditQuery("", first.getLast().id(), "", "", "", "", 3)).collectList().block())
            .extracting(PluginDtos.Audit::target).containsExactly("GET https://one.test");
    }

    /** What a reader typed is found in the row, or the page's own name for an action fits it. The other filters hold for both. */
    @Test void anActionIsFoundByItsCodeBesideTheText() {
        store.append(List.of(
            entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.MANAGEMENT, "call-2", "beta", Action.STOP, "", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.PLUGIN, null, "beta", Action.EGRESS, "GET https://start.test", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.PLUGIN, null, "beta", Action.SERVICE, "a.b.C", Outcome.SUCCEEDED, 1, NOW))).block();
        java.util.function.BiFunction<String, String, List<String>> actions = (text, codes) -> store.audits(
            new PluginStore.AuditQuery("", 0, "", "", text, codes, 100)).map(PluginDtos.Audit::action).collectList().block();
        assertThat(actions.apply("启动", "START")).containsExactly("START");
        assertThat(actions.apply("start.test", "STOP,SERVICE")).containsExactly("SERVICE", "EGRESS", "STOP");
        assertThat(actions.apply("", "START,STOP")).containsExactly("STOP", "START");
        assertThat(actions.apply("nothing like it", "NO_SUCH")).isEmpty();
        assertThat(actions.apply("", "")).hasSize(4);
        assertThat(store.audits(new PluginStore.AuditQuery("alpha", 0, "", "", "", "START,STOP", 100)).collectList().block()).hasSize(1);
        assertThat(store.audits(new PluginStore.AuditQuery("", 0, "PLUGIN", "", "", "START,STOP", 100)).collectList().block()).isEmpty();
    }

    /** The answer of the database can get lost after it took a row; the row is then sent again. */
    @Test void aRowOfACallIsThereOnceHoweverOftenItIsSent() {
        var requested = entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.REQUESTED, 1, NOW);
        var succeeded = entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.SUCCEEDED, 1, NOW);
        var counted = entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "a", Outcome.SUCCEEDED, 1, NOW);
        store.append(List.of(requested)).block();
        store.append(List.of(requested)).block();
        store.append(List.of(succeeded, counted)).block();
        store.append(List.of(succeeded, succeeded, counted)).block();
        assertThat(db.sql("SELECT COUNT(*) AS n FROM plugin_audit").map((row, meta) -> row.get("n", Long.class)).one().block()).isEqualTo(4);
        assertThat(list()).extracting(PluginDtos.Audit::outcome).containsExactly("SUCCEEDED", "SUCCEEDED", "SUCCEEDED");

        // Turning developer mode on is written with the change itself; what fails after that is a second result of the same call.
        store.append(List.of(entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.FAILED, 1, NOW))).block();
        assertThat(list("", "MANAGEMENT", "", "")).extracting(PluginDtos.Audit::outcome).containsExactly("FAILED", "SUCCEEDED");
    }

    /** Only that row is passed over. After a restore the numbers can begin again where there are rows: such a row is an error, not a repeat. */
    @Test void aRowThatCanNotBeWrittenIsNotPassedOverInSilence() {
        store.append(List.of(entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.SUCCEEDED, 1, NOW))).block();
        long taken = list().getFirst().id();
        try {
            executeAsDatabaseOwner("ALTER SEQUENCE starry_api.plugin_audit_id_seq RESTART WITH " + taken);
            assertThatThrownBy(() -> store.append(List.of(entry(Source.MANAGEMENT, "call-2", "beta", Action.STOP, "", Outcome.REQUESTED, 1, NOW))).block())
                .isInstanceOf(DuplicateKeyException.class);
            assertThat(list()).hasSize(1);
        } finally {
            executeAsDatabaseOwner("ALTER SEQUENCE starry_api.plugin_audit_id_seq RESTART WITH " + (taken + 100));
        }
        store.append(List.of(entry(Source.MANAGEMENT, "call-2", "beta", Action.STOP, "", Outcome.REQUESTED, 1, NOW))).block();
        assertThat(list()).hasSize(2);
    }

    @Test void oldRowsAreDeletedABatchAtATimeAndTheirNumberIsSaid() {
        executeAsDatabaseOwner("INSERT INTO starry_api.plugin_audit(plugin_id,actor,action,outcome,detail,occurred_at) "
            + "SELECT 'old','root','START','FAILED','',CURRENT_TIMESTAMP - INTERVAL '91 days' FROM generate_series(1, 10003)");
        store.append(List.of(entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "now", Outcome.SUCCEEDED, 1, NOW))).block();
        assertThat(store.prune().block()).isEqualTo(10_000);
        assertThat(store.prune().block()).isEqualTo(3);
        assertThat(store.prune().block()).isZero();
        assertThat(list()).hasSize(1);
    }

    @Test void aBatchIsWrittenWholeOrNotAtAll() {
        var good = entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "x", Outcome.SUCCEEDED, 1, NOW);
        var bad = entry(Source.PLUGIN, "x".repeat(40), "alpha", Action.EGRESS, "x", Outcome.SUCCEEDED, 1, NOW);
        assertThatThrownBy(() -> store.append(List.of(good, bad)).block()).isInstanceOf(Exception.class);
        assertThat(list()).isEmpty();
        store.append(List.of(good, good)).block();
        assertThat(list()).hasSize(2);
        store.append(List.of()).block();
    }

    /** Whatever a plugin or a caller sends, its row can be written: the texts are cut to what the columns hold. */
    @Test void theLongestAndStrangestTextsAreWritten() {
        String text = "😀字\0\n\"'\\".repeat(1000);
        store.append(List.of(new PluginAuditEntry(Source.MANAGEMENT, null, text, text, text, text, Action.UNKNOWN, text, text, Outcome.CANCELLED, null, text, text,
            Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, NOW, NOW))).block();
        assertThat(list()).singleElement().satisfies(row -> assertThat(row.calls()).isEqualTo(Long.MAX_VALUE));
    }

    @Test void theSummaryCountsCallsAndNotRows() {
        store.append(List.of(
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "a", Outcome.SUCCEEDED, 40, NOW),
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "a", Outcome.DENIED, 3, NOW),
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "a", Outcome.TIMEOUT, 2, NOW),
            entry(Source.PLUGIN, null, "beta", Action.EGRESS, "a", Outcome.FAILED, 1, NOW),
            entry(Source.PLUGIN, null, "beta", Action.EGRESS, "a", Outcome.CANCELLED, 5, NOW),
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "a", Outcome.SUCCEEDED, 1000, NOW.minus(Duration.ofHours(30))),
            entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.REQUESTED, 1, NOW),
            entry(Source.MANAGEMENT, "call-1", "alpha", Action.START, "", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.MANAGEMENT, "call-2", "", Action.INSTALL, "", Outcome.REQUESTED, 1, NOW))).block();
        executeAsDatabaseOwner("INSERT INTO starry_api.plugin_audit(plugin_id,actor,action,outcome,detail) VALUES('old','root','START','FAILED','')");

        var summary = store.usage(NOW.minus(Duration.ofHours(24))).block();
        assertThat(summary.management()).isEqualTo(new PluginDtos.ApiUsage(1, 0, 0));
        assertThat(summary.plugin()).isEqualTo(new PluginDtos.ApiUsage(51, 3, 3));
        assertThat(summary.plugins()).containsExactly(new PluginDtos.PluginUsage("alpha", 45, 3, 2), new PluginDtos.PluginUsage("beta", 6, 0, 1));
        assertThat(store.usage(NOW.plusSeconds(60)).block().plugins()).isEmpty();
    }

    /** The application can add to the audit and read it, and change nothing that is in it but by the function that prunes it. */
    @Test void theApplicationCanNotChangeWhatIsWritten() {
        store.append(List.of(entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "now", Outcome.SUCCEEDED, 1, NOW),
            entry(Source.PLUGIN, null, "alpha", Action.EGRESS, "old", Outcome.SUCCEEDED, 1, NOW.minus(Duration.ofDays(91))))).block();
        for (String sql : new String[] {"UPDATE plugin_audit SET outcome='FAILED'", "DELETE FROM plugin_audit", "TRUNCATE plugin_audit"}) {
            assertThatThrownBy(() -> db.sql(sql).fetch().rowsUpdated().block()).as(sql).hasStackTraceContaining("permission denied");
        }
        assertThat(list()).hasSize(2);
        store.prune().block();
        assertThat(list()).extracting(PluginDtos.Audit::target).containsExactly("now");
    }

    /** What the table held before V34 stays as it was written and can be read. */
    @Test void rowsFromBeforeV34StayAndAreMarkedAsSuch() throws Exception {
        exec("psql", "-U", "starry_api_bootstrap", "-d", "starry_api", "-v", "ON_ERROR_STOP=1", "-c", "CREATE DATABASE plugin_audit_upgrade OWNER starry_api_owner",
            "-c", "GRANT CONNECT ON DATABASE plugin_audit_upgrade TO starry_api_migration, starry_api_runtime");
        exec("psql", "-U", "starry_api_bootstrap", "-d", "plugin_audit_upgrade", "-v", "ON_ERROR_STOP=1", "-c",
            "CREATE SCHEMA starry_api AUTHORIZATION starry_api_owner; GRANT USAGE ON SCHEMA starry_api TO starry_api_runtime;");
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/plugin_audit_upgrade");
        migrate(url, "33");
        try (Connection connection = DriverManager.getConnection(url, MIGRATION_USERNAME, MIGRATION_PASSWORD); var statement = connection.createStatement()) {
            statement.execute("SET ROLE starry_api_owner");
            statement.execute("""
                INSERT INTO starry_api.plugin_audit(plugin_id,actor,action,outcome,detail)
                VALUES('old-plugin','root','DEVELOPER_MODE','ENABLED','plugin agreement accepted'),('old-plugin','root','START','OPERATION_TIMEOUT','started=false')
                """);
            migrate(url, "34");
            try (var rows = statement.executeQuery("SELECT source,call_id,operation,calls,outcome,first_at FROM starry_api.plugin_audit ORDER BY id")) {
                for (String outcome : new String[] {"ENABLED", "OPERATION_TIMEOUT"}) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("source")).isEqualTo("LEGACY");
                    assertThat(rows.getString("call_id")).isNull();
                    assertThat(rows.getString("operation")).isEmpty();
                    assertThat(rows.getLong("calls")).isEqualTo(1);
                    assertThat(rows.getString("outcome")).isEqualTo(outcome);
                    assertThat(rows.getTimestamp("first_at")).isNull();
                }
                assertThat(rows.next()).isFalse();
            }
            for (String values : new String[] {"'MANAGEMENT','ENABLED',1", "'SOMEBODY','SUCCEEDED',1", "'PLUGIN','SUCCEEDED',0"}) {
                assertThatThrownBy(() -> statement.execute("INSERT INTO starry_api.plugin_audit(plugin_id,actor,action,detail,source,outcome,calls) VALUES('a','b','c','',"
                    + values + ")")).as(values).hasMessageContaining("violates check constraint");
            }
            // The version before this one, during an update that is being rolled back, writes the columns it knows.
            statement.execute("INSERT INTO starry_api.plugin_audit(plugin_id,actor,action,outcome,detail) VALUES('old-plugin','root','STOP','SUCCEEDED','')");
        }
    }

    private static void migrate(String url, String target) {
        Flyway.configure().dataSource(url, MIGRATION_USERNAME, MIGRATION_PASSWORD).locations("classpath:db/migration").schemas("starry_api")
            .defaultSchema("starry_api").createSchemas(false).initSql("SET ROLE starry_api_owner").target(target).load().migrate();
    }

    private static void exec(String... command) throws Exception {
        var result = POSTGRES.execInContainer(command);
        assertThat(result.getExitCode()).as(String.join(" ", command) + "\n" + result.getStderr()).isZero();
    }
}
