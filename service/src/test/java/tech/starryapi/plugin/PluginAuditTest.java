package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.admin.DataManagementSecurityService;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.common.ApiException;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.plugin.PluginAuditEntry.Source;

@Timeout(30)
class PluginAuditTest {
    /** Moves only when the test says so. */
    private static final class Time extends Clock {
        private Instant now = Instant.parse("2026-12-23T10:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void pass(Duration time) { now = now.plus(time); }
    }

    private final Time time = new Time();
    private final PluginStore store = mock(PluginStore.class);
    private final PluginLogs logs = new PluginLogs();
    private final PluginAudit audit = new PluginAudit(store, logs, SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), time);
    /** Every batch that was appended. */
    private final List<List<PluginAuditEntry>> batches = new CopyOnWriteArrayList<>();
    private volatile Supplier<Mono<Void>> database = Mono::empty;

    @BeforeEach void setup() {
        when(store.append(anyList())).thenAnswer(call -> Mono.defer(() -> database.get()
            .then(Mono.fromRunnable(() -> batches.add(List.copyOf(call.<List<PluginAuditEntry>>getArgument(0)))))));
    }

    private List<PluginAuditEntry> rows() { return batches.stream().flatMap(List::stream).toList(); }
    private List<String> events() { return logs.list("", 0).stream().map(PluginDtos.Log::event).toList(); }

    private PluginAuditEntry call(String target, Outcome outcome, long millis) { return call("sample", Action.HTTP_REQUEST, target, outcome, millis); }

    private PluginAuditEntry call(String plugin, Action action, String target, Outcome outcome, long millis) {
        return new PluginAuditEntry(Source.PLUGIN, null, plugin, "plugin:" + plugin, plugin, "", action, "GET /a/{id}", target, outcome, 200, "", "",
            1, millis, millis, time.now.minusMillis(millis), time.now);
    }

    private static PluginApiCall start() { return PluginTestSupport.call(Action.START, "sample"); }
    private static Mono<Void> allowed() { return Mono.empty(); }

    // ---- a change ----

    @Test void aCallIsWrittenThenRunsThenIsWrittenAgainAndThenAnswered() {
        var order = new ArrayList<String>();
        database = () -> Mono.fromRunnable(() -> order.add("written"));
        String answer = audit.change(start(), Mono.fromRunnable(() -> order.add("allowed")), () -> {
            order.add("runs");
            return Mono.just("answer");
        }).doOnNext(ignored -> order.add("answered")).block();
        assertThat(answer).isEqualTo("answer");
        assertThat(order).containsExactly("allowed", "written", "runs", "written", "answered");
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED);
        assertThat(rows()).extracting(PluginAuditEntry::callId).doesNotContainNull().containsOnly(rows().getFirst().callId());
    }

    @Test void nothingHappensBeforeSomebodyWaitsForTheAnswer() {
        var ran = new AtomicBoolean();
        audit.change(start(), allowed(), () -> Mono.fromRunnable(() -> ran.set(true)));
        assertThat(ran).isFalse();
        assertThat(rows()).isEmpty();
    }

    @Test void aCallThatIsNotAllowedDoesNotRunAndIsCounted() {
        var ran = new AtomicBoolean();
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> audit.change(start(), Mono.error(new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "no")),
                () -> Mono.fromRunnable(() -> ran.set(true))).block()).isInstanceOf(ApiException.class);
        }
        assertThat(ran).isFalse();
        audit.flush();
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.DENIED);
            assertThat(row.calls()).isEqualTo(3);
            assertThat(row.callId()).as("several calls have no one id").isNull();
        });
    }

    @Test void whatCanNotBeWrittenDownDoesNotRun() {
        database = () -> Mono.error(new IllegalStateException("private-database-message"));
        var ran = new AtomicBoolean();
        assertThatThrownBy(() -> audit.change(start(), allowed(), () -> Mono.fromRunnable(() -> ran.set(true))).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(refusal.getCode()).isEqualTo("PLUGIN_AUDIT_UNAVAILABLE");
                assertThat(refusal.getMessage()).doesNotContain("private-");
            });
        assertThat(ran).isFalse();
        assertThat(events()).containsExactly("AUDIT_WRITE_FAILED");

        // The database can have taken the row and only the answer got lost. What became of the call follows when it is back.
        database = Mono::empty;
        audit.flush();
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.FAILED);
            assertThat(row.status()).isEqualTo(503);
            assertThat(row.errorCode()).isEqualTo("PLUGIN_AUDIT_UNAVAILABLE");
            assertThat(row.callId()).isNotNull();
        });
    }

    @Test void aCallerCanChangeSoMuchInAMinuteAndEveryoneForThemselves() {
        for (int i = 0; i < 5; i++) audit.atMost(5, start()).block();
        assertThatThrownBy(() -> audit.atMost(5, start()).block()).isInstanceOfSatisfying(ApiException.class, refusal -> {
            assertThat(refusal.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(refusal.getCode()).isEqualTo("PLUGIN_TOO_MANY_CHANGES");
        });
        var other = new AdminPrincipal("other", "other-name", "ADMIN", null, false);
        audit.atMost(5, new PluginApiCall(Action.START, "POST /admin/plugins/test", "sample", other, null, "")).block();
        audit.atMost(5, PluginTestSupport.call(Action.STOP, "sample")).block();
        time.pass(Duration.ofMinutes(1));
        audit.atMost(5, start()).block();
    }

    /** What happened has happened: the caller is told, and the line is written when the database is back. */
    @Test void aResultThatCanNotBeWrittenIsKeptAndTheCallerIsStillTold() {
        assertThat(audit.change(start(), allowed(), () -> {
            database = () -> Mono.error(new IllegalStateException());
            return Mono.just("done");
        }).block()).isEqualTo("done");
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED);

        database = Mono::empty;
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED);
        assertThat(rows()).as("still the two halves of one call").extracting(PluginAuditEntry::callId).containsOnly(rows().getFirst().callId());
    }

    @Test void aFailureIsWrittenAndPassedOnAsItIs() {
        var failure = new ApiException(HttpStatus.CONFLICT, "PLUGIN_NOT_READY", "not ready");
        assertThatThrownBy(() -> audit.change(start(), allowed(), () -> Mono.error(failure)).block()).isSameAs(failure);
        assertThatThrownBy(() -> audit.change(start(), allowed(), () -> { throw new IllegalStateException("private-value"); }).block())
            .isInstanceOf(IllegalStateException.class);
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.FAILED).extracting(PluginAuditEntry::errorCode, PluginAuditEntry::detail)
            .containsExactly(tuple("PLUGIN_NOT_READY", ""), tuple("INTERNAL_ERROR", "exception=IllegalStateException"));
        assertThat(rows().toString()).doesNotContain("private-value");
    }

    /** A browser tab that is closed must not leave a plugin half started, nor a line without its result. */
    @Test void aCallerWhoLeavesDoesNotStopWhatHasBegun() throws Exception {
        var running = new CountDownLatch(1);
        var finish = Sinks.<String>one();
        var ended = new CountDownLatch(1);
        var waiting = audit.change(start(), allowed(), () -> {
            running.countDown();
            return finish.asMono().doOnCancel(() -> fail("cancelled")).doOnTerminate(ended::countDown);
        }).subscribe();
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        waiting.dispose();
        finish.tryEmitValue("done");
        assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED);
    }

    @Test void aResultThatWasWrittenWithTheChangeIsNotWrittenTwice() {
        var call = start();
        audit.change(call, allowed(), () -> store.append(List.of(call.succeeded())).then(Mono.fromRunnable(call::recorded))).block();
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED);

        // Written, and then something else fails: that is the result.
        batches.clear();
        var second = start();
        assertThatThrownBy(() -> audit.change(second, allowed(), () -> store.append(List.of(second.succeeded()))
            .then(Mono.fromRunnable(second::recorded)).then(Mono.error(new IllegalStateException()))).block()).isInstanceOf(IllegalStateException.class);
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED, Outcome.FAILED);
    }

    // ---- a read ----

    @Test void aReadIsALineEachTimeAndNotAnsweredWithoutIt() {
        assertThat(audit.read(start(), allowed(), () -> Mono.just("config")).block()).isEqualTo("config");
        assertThat(audit.read(start(), allowed(), () -> Mono.just("config")).block()).isEqualTo("config");
        assertThat(rows()).hasSize(2).extracting(PluginAuditEntry::outcome).containsOnly(Outcome.SUCCEEDED);
        assertThatThrownBy(() -> audit.read(start(), allowed(), () -> Mono.error(new ApiException(HttpStatus.NOT_FOUND, "PLUGIN_NOT_FOUND", "no"))).block())
            .isInstanceOf(ApiException.class);
        assertThat(rows().getLast().errorCode()).isEqualTo("PLUGIN_NOT_FOUND");

        database = () -> Mono.error(new IllegalStateException());
        assertThatThrownBy(() -> audit.read(start(), allowed(), () -> Mono.just("config")).block()).isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("PLUGIN_AUDIT_UNAVAILABLE");
    }

    @Test void whatAPageRepeatsIsWrittenOnlyWhenItIsRefusedOrThePluginFails() {
        var refused = new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "no");
        var failed = new ApiException(HttpStatus.BAD_GATEWAY, "PLUGIN_OPERATION_FAILED", "no");
        assertThat(audit.poll(start(), allowed(), true, () -> Mono.just("state")).block()).isEqualTo("state");
        assertThatThrownBy(() -> audit.poll(start(), allowed(), false, () -> Mono.error(failed)).block()).isSameAs(failed);
        audit.flush();
        assertThat(rows()).isEmpty();

        assertThatThrownBy(() -> audit.poll(start(), allowed(), true, () -> Mono.error(failed)).block()).isSameAs(failed);
        assertThatThrownBy(() -> audit.poll(start(), allowed(), false, () -> Mono.error(refused)).block()).isSameAs(refused);
        assertThatThrownBy(() -> audit.poll(start(), Mono.error(refused), false, () -> Mono.just("state")).block()).isSameAs(refused);
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::outcome, PluginAuditEntry::calls)
            .containsExactlyInAnyOrder(tuple(Outcome.FAILED, 1L), tuple(Outcome.DENIED, 2L));
    }

    /** A panel asks again and again, and its browser tab is closed in between: what the plugin did is known all the same. */
    @Test void aPanelCommandWhoseCallerLeavesIsFollowedToItsEnd() {
        var answer = Sinks.<String>one();
        audit.poll(start(), allowed(), true, () -> answer.asMono().doOnCancel(() -> fail("cancelled"))).subscribe().dispose();
        answer.tryEmitError(new ApiException(HttpStatus.BAD_REQUEST, "PLUGIN_OPERATION_FAILED", "no"));
        audit.flush();
        assertThat(rows()).singleElement().extracting(PluginAuditEntry::outcome, PluginAuditEntry::errorCode)
            .containsExactly(Outcome.FAILED, "PLUGIN_OPERATION_FAILED");
    }

    // ---- calls of plugins ----

    @Test void identicalCallsAreCountedAndDifferentOnesAreNot() {
        for (int i = 1; i <= 4; i++) audit.plugin(call("/a/1", Outcome.SUCCEEDED, i * 10), false);
        audit.plugin(call("/a/2", Outcome.SUCCEEDED, 5), false);
        audit.plugin(call("/a/1", Outcome.FAILED, 7), false);
        audit.plugin(call("other", Action.HTTP_REQUEST, "/a/1", Outcome.SUCCEEDED, 9), false);
        assertThat(rows()).as("nothing is written on the plugin's thread").isEmpty();
        audit.flush();
        assertThat(batches).as("in one go").hasSize(1);
        assertThat(rows()).extracting(PluginAuditEntry::pluginId, PluginAuditEntry::target, PluginAuditEntry::outcome, PluginAuditEntry::calls,
            PluginAuditEntry::durationMs, PluginAuditEntry::maxDurationMs).containsExactly(
            tuple("sample", "/a/1", Outcome.SUCCEEDED, 4L, 100L, 40L), tuple("sample", "/a/2", Outcome.SUCCEEDED, 1L, 5L, 5L),
            tuple("sample", "/a/1", Outcome.FAILED, 1L, 7L, 7L), tuple("other", "/a/1", Outcome.SUCCEEDED, 1L, 9L, 9L));
        assertThat(audit.unwritten()).isZero();
    }

    /** The first call shows at once; what repeats follows as one row for each stretch of time, and none of it is lost. */
    @Test void aRepeatedReadIsOneRowInTenMinutesAndAChangeOneInAMinute() {
        Instant began = time.now;
        for (int second = 0; second < 25 * 60; second += 5) {
            audit.plugin(call("/read", Outcome.SUCCEEDED, 1), false);
            audit.plugin(call("/change", Outcome.SUCCEEDED, 1), true);
            audit.flush();
            time.pass(Duration.ofSeconds(5));
        }
        audit.flushForReader().block();
        var reads = rows().stream().filter(row -> row.target().equals("/read")).toList();
        var changes = rows().stream().filter(row -> row.target().equals("/change")).toList();
        assertThat(reads).as("now, and after 10 and 20 minutes, and what the reader asked for").hasSize(4);
        assertThat(changes).hasSizeBetween(25, 27);
        assertThat(reads.stream().mapToLong(PluginAuditEntry::calls).sum()).isEqualTo(300);
        assertThat(changes.stream().mapToLong(PluginAuditEntry::calls).sum()).isEqualTo(300);
        assertThat(reads.getFirst().calls()).isEqualTo(1);
        assertThat(reads.get(1).firstAt()).isAfterOrEqualTo(began);
        assertThat(reads.get(1).at()).isAfter(reads.get(1).firstAt());
    }

    /** A plugin that walks over thousands of accounts must not fill the table. */
    @Test void aPluginThatCallsManyThingsSharesALineAfterTheFirstHundred() {
        for (int i = 0; i < 5000; i++) audit.plugin(call("/a/" + i, Outcome.SUCCEEDED, 1), false);
        audit.plugin(call("other", Action.HTTP_REQUEST, "/a/1", Outcome.SUCCEEDED, 1), false);
        for (int i = 0; i < 3; i++) audit.flush();
        assertThat(rows()).hasSize(102);
        assertThat(rows()).filteredOn(row -> row.target().equals("*")).singleElement().satisfies(row -> {
            assertThat(row.pluginId()).isEqualTo("sample");
            assertThat(row.calls()).isEqualTo(4900);
            assertThat(row.operation()).isEqualTo("GET /a/{id}");
        });
        assertThat(rows()).as("another plugin is not in its way").filteredOn(row -> row.pluginId().equals("other")).hasSize(1);
        time.pass(Duration.ofMinutes(1));
        batches.clear();
        audit.plugin(call("/a/9999", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::target).containsExactly("/a/9999");
    }

    /** The same for somebody who tries one plugin after the other through the management API. */
    @Test void refusalsForManyPluginsShareALineToo() {
        for (int i = 0; i < 300; i++) {
            var attempt = PluginTestSupport.call(Action.START, "guess-" + i);
            assertThatThrownBy(() -> audit.change(attempt, Mono.error(new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "no")), Mono::empty).block())
                .isInstanceOf(ApiException.class);
        }
        for (int i = 0; i < 3; i++) audit.flush();
        assertThat(rows()).hasSize(101);
        assertThat(rows()).filteredOn(row -> row.pluginId().equals("*")).singleElement().extracting(PluginAuditEntry::calls).isEqualTo(200L);
    }

    /** What a caller can make up (a plugin, an address, a command) makes no more rows than the rest. */
    @Test void whatACallerMakesUpDoesNotFillTheAudit() {
        var refusal = new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_RPC_FORBIDDEN", "no");
        for (int i = 0; i < 5000; i++) {
            audit.count(new PluginApiCall(Action.MODULE_RPC, "POST /rpc", "p" + i, PluginTestSupport.ROOT, null, "10.0." + i / 250 + "." + i % 250)
                .note("command", "c" + i), refusal);
        }
        assertThat(audit.unwritten()).isEqualTo(101);
        flushAll();
        assertThat(rows()).filteredOn(row -> row.pluginId().equals("*")).singleElement().satisfies(row -> {
            assertThat(row.calls()).isEqualTo(4900);
            assertThat(row.clientAddress()).isEqualTo("*");
            assertThat(row.detail()).isEmpty();
            assertThat(row.actor()).isEqualTo("root");
            assertThat(row.errorCode()).isEqualTo("PLUGIN_RPC_FORBIDDEN");
        });
        assertThat(rows().getFirst().clientAddress()).as("until then each is told").isEqualTo("10.0.0.0");
    }

    private void flushAll() { while (audit.unwritten() > 0) { int before = audit.unwritten(); audit.flush(); if (audit.unwritten() == before) return; } }

    /** Calls from another address are another line: the one that is written says where they came from. */
    @Test void twoAddressesAreTwoLines() {
        var refusal = new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "no");
        for (String address : List.of("10.0.0.1", "10.0.0.2", "10.0.0.1")) {
            audit.count(new PluginApiCall(Action.START, "POST /start", "p", PluginTestSupport.ROOT, null, address), refusal);
        }
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::clientAddress, PluginAuditEntry::calls).containsExactly(tuple("10.0.0.1", 2L), tuple("10.0.0.2", 1L));
    }

    /** Beyond what fits, a call is still counted: by what it did and how it ended. */
    @Test void theMemoryIsLimitedAndNoCallIsLeftOut() {
        for (int plugin = 0; plugin < 30; plugin++) {
            for (int i = 0; i < 100; i++) audit.plugin(call("p" + plugin, Action.HTTP_REQUEST, "/a/" + i, Outcome.SUCCEEDED, 1), false);
            audit.plugin(call("p" + plugin, Action.EGRESS, "GET https://a.test", Outcome.FAILED, 1), false);
        }
        assertThat(audit.unwritten()).isEqualTo(PluginAudit.MAX_PENDING + 2);
        assertThat(logs.list("", 0)).as("said once").singleElement().satisfies(entry -> {
            assertThat(entry.event()).isEqualTo("AUDIT_BUFFER_FULL");
            assertThat(entry.fields()).containsEntry("rows", "2000");
        });
        audit.flush();
        assertThat(rows()).as("a batch at a time").hasSize(200);
        flushAll();
        assertThat(rows().stream().mapToLong(PluginAuditEntry::calls).sum()).isEqualTo(3030);
        assertThat(rows()).filteredOn(row -> row.actor().equals("*")).extracting(PluginAuditEntry::action, PluginAuditEntry::outcome, PluginAuditEntry::pluginId,
            PluginAuditEntry::actorName, PluginAuditEntry::target).containsExactly(tuple(Action.HTTP_REQUEST, Outcome.SUCCEEDED, "*", "*", "*"),
            tuple(Action.EGRESS, Outcome.FAILED, "*", "*", "*"));
    }

    @Test void resultsThatWaitForTheDatabaseAreLimitedToo() {
        database = () -> Mono.error(new IllegalStateException());
        for (int i = 0; i < 2 * PluginAudit.MAX_PENDING + 500; i++) {
            assertThatThrownBy(() -> audit.change(start(), allowed(), Mono::empty).block()).isInstanceOf(ApiException.class);
        }
        assertThat(audit.unwritten()).isEqualTo(2 * PluginAudit.MAX_PENDING + 1);
        database = Mono::empty;
        flushAll();
        assertThat(rows().stream().mapToLong(PluginAuditEntry::calls).sum()).isEqualTo(2 * PluginAudit.MAX_PENDING + 500);
    }

    // ---- calls that take long ----

    private PluginApiObserver.Call open(String plugin, String target) {
        var call = PluginTestSupport.observer(plugin, audit, logs).call(Action.EGRESS, "PluginEgress.exchange", target, Map.of("route", "direct"), false);
        call.begun();
        return call;
    }

    /** A plugin that never ends a call would otherwise never have made it. */
    @Test void aCallThatStaysOpenIsWrittenBeforeItEnds() {
        var call = open("sample", "GET https://a.test");
        audit.flush();
        audit.announceOpenCalls(Duration.ofMinutes(5));
        audit.flush();
        assertThat(rows()).as("not yet").isEmpty();
        for (int i = 0; i < 3; i++) audit.announceOpenCalls(Duration.ZERO);
        audit.flush();
        assertThat(rows()).as("once").singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.REQUESTED);
            assertThat(row.target()).isEqualTo("GET https://a.test");
            assertThat(row.detail()).isEqualTo("route=direct");
            assertThat(row.actor()).isEqualTo("plugin:sample");
        });
        call.answeredByRemote(200);
        audit.announceOpenCalls(Duration.ZERO);
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactly(Outcome.REQUESTED, Outcome.SUCCEEDED);
        assertThat(rows()).extracting(PluginAuditEntry::callId).doesNotContainNull().containsOnly(rows().getFirst().callId());

        // One that ends in time is counted with the others like it.
        open("sample", "GET https://a.test").answeredByRemote(200);
        audit.announceOpenCalls(Duration.ZERO);
        audit.flush();
        assertThat(rows()).last().extracting(PluginAuditEntry::callId).isNull();
    }

    /** What the page is told of a row without a result. It can not know it: a call takes as long as it takes. */
    private List<Boolean> running(String... calls) {
        return audit.withRunning(() -> Mono.just(java.util.Arrays.stream(calls).map(call -> listed(call, Outcome.REQUESTED, Instant.EPOCH)).toList()))
            .block().stream().map(PluginDtos.Audit::running).toList();
    }

    private static PluginDtos.Audit listed(String call, Outcome outcome, Instant at) {
        return new PluginDtos.Audit(1, at, "sample", "root", "START", outcome.name(), "", "MANAGEMENT", call, "", "", "", "", null, "", 1, 0, 0, at, null);
    }

    @Test void aRowWithoutAResultSaysWhetherItsCallIsStillRunning() {
        var finish = Sinks.<String>one();
        audit.change(start(), allowed(), finish::asMono).subscribe();
        var call = open("sample", "GET https://a.test");
        audit.announceOpenCalls(Duration.ZERO);
        audit.flush();
        String changing = rows().getFirst().callId(), open = rows().getLast().callId();
        assertThat(running(changing, open, "from-before-the-restart")).containsExactly(true, true, false);

        // Ended, and the database does not take the results: they are known, and written when it is back.
        database = () -> Mono.error(new IllegalStateException());
        finish.tryEmitValue("done");
        call.answeredByRemote(200);
        assertThat(running(changing, open)).containsExactly(true, true);
        audit.flush();
        assertThat(running(changing, open)).containsExactly(true, true);
        var writing = Sinks.<Void>one();
        database = writing::asMono;
        time.pass(PluginAudit.RETRY_AFTER);
        audit.flush();
        assertThat(running(changing, open)).as("while they are written").containsExactly(true, true);
        writing.tryEmitEmpty();
        assertThat(rows()).extracting(PluginAuditEntry::outcome).containsExactlyInAnyOrder(Outcome.REQUESTED, Outcome.REQUESTED, Outcome.SUCCEEDED, Outcome.SUCCEEDED);
        assertThat(running(changing, open)).containsExactly(false, false);
    }

    /** The rows are read, and by the time they are here the call has ended: what the page was told is what was so when they were read. */
    @Test void aCallThatEndsWhileTheAuditIsReadWasRunning() {
        var finish = Sinks.<String>one();
        audit.change(start(), allowed(), finish::asMono).subscribe();
        String id = rows().getFirst().callId();
        assertThat(audit.withRunning(() -> Mono.fromSupplier(() -> {
            var read = List.of(listed(id, Outcome.REQUESTED, rows().getFirst().at()));
            finish.tryEmitValue("done");
            return read;
        })).block()).extracting(PluginDtos.Audit::running).containsExactly(true);
        assertThat(running(id)).containsExactly(false);

        // One that begins and ends while the rows are read.
        assertThat(audit.withRunning(() -> Mono.fromSupplier(() -> {
            audit.change(start(), allowed(), () -> Mono.just("done")).block();
            return List.of(listed(rows().getLast().callId(), Outcome.REQUESTED, rows().getLast().at()));
        })).block()).extracting(PluginDtos.Audit::running).containsExactly(true);
    }

    @Test void onlyARowWithoutAResultSaysWhetherItIsRunning() {
        assertThat(audit.withRunning(() -> Mono.just(List.of(listed("call-1", Outcome.SUCCEEDED, Instant.now()), listed(null, Outcome.DENIED, Instant.now()),
            listed(null, Outcome.REQUESTED, Instant.now())))).block()).extracting(PluginDtos.Audit::running).containsOnlyNulls();
    }

    @Test void manyOpenCallsAreWrittenAHundredInAMinuteAndLeaveTheOthersAlone() {
        for (int i = 0; i < 250; i++) open("sample", "GET https://a" + i + ".test");
        for (int i = 0; i < 20; i++) audit.announceOpenCalls(Duration.ZERO);
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        flushAll();
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.REQUESTED).hasSize(100);
        assertThat(rows()).as("its other calls keep their lines").extracting(PluginAuditEntry::target).contains("/a/1");
        time.pass(Duration.ofMinutes(1));
        audit.announceOpenCalls(Duration.ZERO);
        flushAll();
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.REQUESTED).hasSize(200);
    }

    // ---- the database is away ----

    @Test void rowsWaitForTheDatabaseAndAreCountedOnWithWhatCameMeanwhile() {
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 10), false);
        database = () -> Mono.error(new IllegalStateException("private-database-message"));
        audit.flush();
        assertThat(audit.unwritten()).isEqualTo(1);
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 30), false);
        audit.flush();
        verify(store, times(1)).append(anyList());
        time.pass(PluginAudit.RETRY_AFTER);
        audit.flush();
        assertThat(events()).as("said once and not at every attempt").containsExactly("AUDIT_WRITE_FAILED");
        assertThat(logs.list("", 0).toString()).doesNotContain("private-");

        database = Mono::empty;
        time.pass(PluginAudit.RETRY_AFTER);
        audit.flush();
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.calls()).isEqualTo(2);
            assertThat(row.durationMs()).isEqualTo(40);
            assertThat(row.maxDurationMs()).isEqualTo(30);
        });
        assertThat(audit.unwritten()).isZero();
        database = () -> Mono.error(new IllegalStateException());
        audit.plugin(call("/a/2", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        assertThat(events()).as("said again when it goes away again").containsExactly("AUDIT_WRITE_FAILED", "AUDIT_WRITE_FAILED");
    }

    @Test void nothingIsTakenOutWhileTheDatabaseIsInMaintenance() {
        var security = mock(DataManagementSecurityService.class);
        var locked = new AtomicBoolean(true);
        when(security.isLocked()).thenAnswer(call -> Mono.fromSupplier(locked::get));
        var audit = new PluginAudit(store, logs, new SystemMaintenanceTaskGate(security), time);
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        audit.flushForReader().block();
        verify(store, never()).append(anyList());
        assertThat(audit.unwritten()).isEqualTo(1);
        locked.set(false);
        audit.flush();
        assertThat(rows()).hasSize(1);
    }

    /** One write at a time: a slow database is not asked again, and the same rows are not written twice. */
    @Test void aSlowWriteIsNotOvertaken() {
        var slow = Sinks.<Void>one();
        database = slow::asMono;
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.plugin(call("/a/2", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        verify(store, times(1)).append(anyList());
        slow.tryEmitEmpty();
        assertThat(rows()).hasSize(1);
        database = Mono::empty;
        audit.flush();
        assertThat(rows()).extracting(PluginAuditEntry::target).containsExactly("/a/1", "/a/2");
        assertThat(audit.unwritten()).as("the repeated one waits for its time").isEqualTo(1);
    }

    // ---- a reader ----

    @Test void aReaderSeesWhatWaitsOnceAMinute() {
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        assertThat(rows()).hasSize(1);
        audit.flushForReader().block();
        assertThat(rows()).extracting(PluginAuditEntry::calls).containsExactly(1L, 1L);
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flushForReader().block();
        assertThat(rows()).as("a page that reloads all the time makes no rows").hasSize(2);
        time.pass(Duration.ofMinutes(1));
        audit.flushForReader().block();
        assertThat(rows()).hasSize(3);
    }

    /** What is being written when somebody opens the page is on it, and so is what is behind it. */
    @Test void aReaderWaitsForWhatIsBeingWrittenAndForTheRest() throws Exception {
        for (String plugin : List.of("a", "b", "c")) for (int i = 0; i < 90; i++) {
            audit.plugin(call(plugin, Action.HTTP_REQUEST, "/a/" + i, Outcome.SUCCEEDED, 1), false);
        }
        var slow = Sinks.<Void>one();
        database = slow::asMono;
        audit.flush();
        var reader = audit.flushForReader().toFuture();
        var another = audit.flushForReader().toFuture();
        assertThat(reader).isNotDone();
        database = Mono::empty;
        slow.tryEmitEmpty();
        reader.get(2, TimeUnit.SECONDS);
        another.get(2, TimeUnit.SECONDS);
        assertThat(rows()).hasSize(270);
    }

    @Test void aReaderWhoFoundNothingToWriteDoesNotUseUpTheMinute() {
        audit.flushForReader().block();
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flushForReader().block();
        assertThat(rows()).hasSize(2);
    }

    @Test void aReaderDoesNotWaitForADatabaseThatDoesNotAnswer() {
        database = Mono::never;
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        long start = System.nanoTime();
        audit.flushForReader().block();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(6));
    }

    // ---- the server log, and old rows ----

    /** The server log has every management call that is a row of its own, and the first of those that are counted. */
    @Test void managementCallsAreInTheServerLogToo() {
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("tech.starryapi.plugins.audit");
        var lines = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var level = log.getLevel();
        lines.start();
        log.setLevel(ch.qos.logback.classic.Level.INFO);
        log.addAppender(lines);
        try {
            audit.change(start(), allowed(), Mono::empty).block();
            audit.read(PluginTestSupport.call(Action.READ_CONFIG, "sample"), allowed(), () -> Mono.just("private-config")).block();
            for (int i = 0; i < 3; i++) audit.count(PluginTestSupport.call(Action.STOP, "sample"), new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_ROOT_REQUIRED", "no"));
            audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        } finally {
            log.detachAppender(lines);
            log.setLevel(level);
        }
        assertThat(lines.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).satisfiesExactly(
            line -> assertThat(line).startsWith("plugin=sample action=START ").contains("outcome=SUCCEEDED", "status=200", "actor=root", " call="),
            line -> assertThat(line).contains("action=READ_CONFIG", "outcome=SUCCEEDED").doesNotContain("private-config"),
            line -> assertThat(line).contains("action=STOP", "outcome=DENIED", "code=PLUGIN_ROOT_REQUIRED").doesNotContain("call="));
    }

    @Test void oldRowsAreDeletedBatchByBatchUntilThereAreNoMore() {
        when(store.prune()).thenReturn(Mono.just(10_000L), Mono.just(10_000L), Mono.just(12L), Mono.just(0L));
        audit.prune();
        verify(store, times(3)).prune();
    }

    // ---- the end ----

    @Test void whatWaitsIsWrittenWhenTheServiceStops() {
        for (int i = 0; i < 90; i++) for (String plugin : List.of("a", "b", "c")) {
            audit.plugin(call(plugin, Action.EGRESS, "t" + i, Outcome.SUCCEEDED, 1), false);
        }
        audit.flush();
        audit.plugin(call("a", Action.EGRESS, "t1", Outcome.SUCCEEDED, 1), false);
        audit.close();
        assertThat(rows()).hasSize(271);
        assertThat(audit.unwritten()).isZero();
        assertThat(events()).isEmpty();
    }

    @Test void theServiceStopsAlsoWhenTheDatabaseIsAway() {
        database = () -> Mono.error(new IllegalStateException());
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        long start = System.nanoTime();
        audit.close();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(events()).containsExactly("AUDIT_WRITE_FAILED", "AUDIT_CALLS_DROPPED");
        assertThat(logs.list("", 0).getLast().fields()).containsEntry("rows", "1").containsEntry("at", "shutdown");
    }

    @Test void theStopWaitsForAWriteThatIsUnderWay() throws Exception {
        var slow = Sinks.<Void>one();
        database = slow::asMono;
        audit.plugin(call("/a/1", Outcome.SUCCEEDED, 1), false);
        audit.flush();
        var closed = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> { audit.close(); closed.countDown(); });
        assertThat(closed.await(300, TimeUnit.MILLISECONDS)).isFalse();
        slow.tryEmitEmpty();
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(rows()).hasSize(1);
    }

    // ---- many threads ----

    @Test void noCallIsLostWhenManyThreadsCallWhileItIsWritten() throws Exception {
        var audit = new PluginAudit(store, logs, SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction());
        var stop = new AtomicBoolean();
        var flusher = Thread.ofPlatform().start(() -> { while (!stop.get()) audit.flush(); });
        var made = new AtomicInteger();
        var threads = new ArrayList<Thread>();
        for (int t = 0; t < 8; t++) {
            String plugin = "p" + t % 3;
            threads.add(Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 5000; i++) {
                    audit.plugin(call(plugin, Action.HTTP_REQUEST, "/a/" + i % 150, Outcome.SUCCEEDED, 1), i % 2 == 0);
                    made.incrementAndGet();
                }
            }));
        }
        for (var thread : threads) thread.join();
        stop.set(true);
        flusher.join();
        audit.close();
        assertThat(rows().stream().mapToLong(PluginAuditEntry::calls).sum()).isEqualTo(made.get()).isEqualTo(40_000);
        assertThat(rows().size()).as("and they are few rows").isLessThan(1000);
    }
}
