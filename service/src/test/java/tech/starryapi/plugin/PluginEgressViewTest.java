package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginWireEvent;

@Timeout(15)
class PluginEgressViewTest {
    private final PluginLogs logs = new PluginLogs();
    private final PluginStore store = mock(PluginStore.class);
    private final List<PluginAuditEntry> rows = PluginTestSupport.collectRows(store);
    private final PluginAudit audit = PluginTestSupport.audit(store, logs);
    private final PluginApiObserver observer = PluginTestSupport.observer("sample", audit, logs);
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final Sinks.Empty<Void> revoked = Sinks.empty();
    private final AtomicInteger running = new AtomicInteger();
    private final PluginEgressView.Scope scope = new PluginEgressView.Scope() {
        @Override public void begin() { if (!active.get()) throw PluginRefusal.revoked(); running.incrementAndGet(); }
        @Override public void end() { running.decrementAndGet(); }
        @Override public boolean active() { return active.get(); }
        @Override public Mono<Void> revoked() { return revoked.asMono(); }
    };

    private static final PluginWireEvent HEAD = new PluginWireEvent.Head(200, Map.of("set-cookie", List.of("private-cookie")));

    private static PluginEgressRequest request() {
        return new PluginEgressRequest("account-1", null, "post", URI.create("https://api.example.test:8443/v1/private-path?key=private-query"),
            Map.of("Authorization", List.of("Bearer private-token")), "private-body".getBytes());
    }

    private PluginEgressView view(PluginEgress egress) { return new PluginEgressView(egress, observer, scope); }

    private PluginAuditEntry row() {
        audit.flush();
        assertThat(rows).hasSize(1);
        assertThat(running).as("what began has ended").hasValue(0);
        assertThat(rows.toString() + logs.list("", 0)).doesNotContain("private-");
        return rows.getFirst();
    }

    private static PluginWireEvent data() { return new PluginWireEvent.Data(new byte[] {1}); }

    @Test void everythingPassesThroughAndTheCallIsWrittenDownWithItsServerOnly() {
        var sent = new ArrayList<PluginEgressRequest>();
        var events = List.of(HEAD, data(), data());
        var request = request();
        StepVerifier.create(view(asked -> { sent.add(asked); return Flux.fromIterable(events); }).exchange(request))
            .expectNextSequence(events).verifyComplete();
        assertThat(sent).as("the request itself").singleElement().isSameAs(request);
        var row = row();
        assertThat(row.action()).isEqualTo(Action.EGRESS);
        assertThat(row.operation()).isEqualTo("PluginEgress.exchange");
        assertThat(row.target()).isEqualTo("POST https://api.example.test:8443");
        assertThat(row.detail()).isEqualTo("route=account");
        assertThat(row.outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(row.status()).isEqualTo(200);
        assertThat(logs.list("sample", 0)).singleElement().satisfies(entry -> {
            assertThat(entry.source()).isEqualTo("API");
            assertThat(entry.level()).isEqualTo("DEBUG");
            assertThat(entry.event()).isEqualTo("EGRESS");
            assertThat(entry.message()).as("what there is to say is in the fields").isEmpty();
            assertThat(entry.fields()).containsKeys("operation", "target", "outcome", "status", "duration_ms").containsEntry("route", "account");
        });
    }

    @Test void itNamesTheWayOut() {
        for (var way : Map.of("channel", new PluginEgressRequest(null, UUID.randomUUID(), "GET", URI.create("http://a.test/x"), null, null),
            "direct", new PluginEgressRequest(null, null, "GET", URI.create("http://a.test/x"), null, null)).entrySet()) {
            rows.clear();
            view(asked -> Flux.just(HEAD)).exchange(way.getValue()).blockLast();
            var row = row();
            assertThat(row.detail()).isEqualTo("route=" + way.getKey());
            assertThat(row.target()).isEqualTo("GET http://a.test");
        }
    }

    /** What the service answers is an answer, also when it is a refusal: none of this host's. */
    @Test void aRefusalOfTheRemoteServerIsAFailureAndNoneOfThisHost() {
        for (int status : new int[] {401, 403, 429, 500}) {
            rows.clear();
            view(asked -> Flux.just(new PluginWireEvent.Head(status, Map.of()), data())).exchange(request()).blockLast();
            assertThat(row().outcome()).as("" + status).isEqualTo(Outcome.FAILED);
            assertThat(rows.getFirst().status()).isEqualTo(status);
        }
    }

    @Test void aFailureSaysWhetherTheRequestLeft() {
        Map.of(new PluginEgressException("private-host", false, null), "NOT_SENT", new PluginEgressException("private-host", true, null), "NO_ANSWER")
            .forEach((failure, code) -> {
                rows.clear();
                StepVerifier.create(view(asked -> Flux.error(failure)).exchange(request())).expectErrorMatches(seen -> seen == failure).verify();
                assertThat(row().errorCode()).isEqualTo(code);
                assertThat(rows.getFirst().outcome()).isEqualTo(Outcome.FAILED);
            });
        rows.clear();
        StepVerifier.create(view(asked -> Flux.just(HEAD).concatWith(Flux.error(new java.io.IOException("private-host")))).exchange(request()))
            .expectNext(HEAD).expectError(java.io.IOException.class).verify();
        assertThat(row().errorCode()).as("cut short after the answer had begun").isEqualTo("IOException");
        assertThat(rows.getFirst().status()).isEqualTo(200);
    }

    @Test void aRequestTheHostDoesNotTakeIsRefused() {
        StepVerifier.create(view(asked -> Flux.error(new IllegalArgumentException("private-url"))).exchange(request()))
            .expectError(IllegalArgumentException.class).verify();
        assertThat(row().outcome()).isEqualTo(Outcome.DENIED);
        assertThat(rows.getFirst().errorCode()).isEqualTo("INVALID_REQUEST");
    }

    /** A plugin often needs the head and no more, or stops at the event it waited for: that is no failure. */
    @Test void aReaderWhoLeavesAfterTheAnswerHasWhatItCameFor() {
        assertThat(view(asked -> Flux.just(HEAD, data(), data())).exchange(request()).next().block()).isSameAs(HEAD);
        assertThat(row().outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(rows.getFirst().status()).isEqualTo(200);
        rows.clear();
        StepVerifier.create(view(asked -> Flux.never()).exchange(request())).thenAwait(Duration.ofMillis(20)).thenCancel().verify();
        assertThat(row().outcome()).as("one that leaves before gave up").isEqualTo(Outcome.CANCELLED);
    }

    @Test void theReadersDemandReachesTheConnection() {
        var source = TestPublisher.<PluginWireEvent>create();
        var asked = new CopyOnWriteArrayList<Long>();
        StepVerifier.create(view(ignored -> source.flux().doOnRequest(asked::add)).exchange(request()), 0)
            .thenRequest(1).then(() -> source.next(HEAD)).expectNext(HEAD)
            .thenRequest(2).then(() -> source.next(data(), data())).expectNextCount(2)
            .then(source::complete).verifyComplete();
        assertThat(asked).as("nothing asks for more than the reader did").containsExactly(1L, 2L);
        source.assertNotCancelled();
    }

    @Test void aPluginThatHasBeenTakenDownSendsNothing() {
        active.set(false);
        var sent = new AtomicBoolean();
        StepVerifier.create(view(asked -> { sent.set(true); return Flux.just(HEAD); }).exchange(request())).expectError(IllegalStateException.class).verify();
        assertThat(sent).isFalse();
        audit.flush();
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.DENIED);
            assertThat(row.errorCode()).isEqualTo("PLUGIN_REVOKED");
        });
        assertThat(running).hasValue(0);
    }

    @Test void whatIsInFlightEndsWhenThePluginIsTakenDown() {
        var source = TestPublisher.<PluginWireEvent>create();
        StepVerifier.create(view(asked -> source.flux()).exchange(request()))
            .then(() -> source.next(HEAD)).expectNext(HEAD)
            .then(() -> { active.set(false); revoked.tryEmitEmpty(); })
            .expectError(IllegalStateException.class).verify();
        source.assertCancelled();
        assertThat(row().outcome()).isEqualTo(Outcome.CANCELLED);
        assertThat(rows.getFirst().errorCode()).isEqualTo("PLUGIN_REVOKED");
    }

    /**
     * A missing class or a stack overflow in the plugin's own operators: Reactor lets it through, and neither side hears of an end. The
     * plugin's stop must not wait for a request that has gone.
     */
    @Test void anErrorInTheReadersCodeDoesNotLeaveTheRequestRunningForEver() {
        var source = TestPublisher.<PluginWireEvent>create();
        view(asked -> source.flux()).exchange(request()).doOnNext(event -> { throw new NoClassDefFoundError("private-class"); }).subscribe();
        assertThatThrownBy(() -> source.next(HEAD)).isInstanceOf(NoClassDefFoundError.class);
        assertThat(running).hasValue(1);
        active.set(false);
        revoked.tryEmitEmpty();
        source.assertCancelled();
        assertThat(row().errorCode()).isEqualTo("PLUGIN_REVOKED");
    }

    @Test void everySubscriptionIsARequestOfItsOwn() {
        var sent = new AtomicInteger();
        var exchange = view(asked -> { sent.incrementAndGet(); return Flux.just(HEAD); }).exchange(request());
        assertThat(sent).as("nothing is sent before somebody reads").hasValue(0);
        exchange.blockLast();
        exchange.blockLast();
        assertThat(sent).hasValue(2);
        assertThat(row().calls()).isEqualTo(2);
    }
}
