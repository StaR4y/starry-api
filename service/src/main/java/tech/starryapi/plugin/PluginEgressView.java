package tech.starryapi.plugin;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The host's outbound HTTP as one plugin gets it: every request is written down with the server it went to, a plugin whose context
 * has been revoked can not send any more, and what it has in flight then is cancelled. Nothing else changes: events, failures and
 * the reader's demand pass through as they are.
 */
final class PluginEgressView implements PluginEgress {

    /** How the plugin's context counts what is in flight, and says that it has ended. */
    interface Scope {
        /** @throws PluginRefusal when the context has been revoked; otherwise {@link #end} follows once */
        void begin();
        void end();
        boolean active();
        /** Completes when the context is revoked. */
        Mono<Void> revoked();
    }

    private final PluginEgress egress;
    private final PluginApiObserver observer;
    private final Scope scope;

    PluginEgressView(PluginEgress egress, PluginApiObserver observer, Scope scope) {
        this.egress = egress;
        this.observer = observer;
        this.scope = scope;
    }

    @Override
    public Flux<PluginWireEvent> exchange(PluginEgressRequest request) {
        return Flux.defer(() -> {
            var call = observer.call(Action.EGRESS, "PluginEgress.exchange", target(request), Map.of("route", route(request)), false);
            try {
                scope.begin();
                call.begun();
            } catch (RuntimeException refusal) {
                call.failed(refusal);
                throw refusal;
            }
            // Set before the reader sees the event, and read when the exchange ends: on the thread of either, one after the other.
            var status = new AtomicReference<Integer>();
            return egress.exchange(request)
                .doOnNext(event -> { if (event instanceof PluginWireEvent.Head head) status.set(head.status()); })
                .doOnError(failure -> call.failed(status.get(), failure))
                .doOnComplete(() -> { if (status.get() == null) call.succeeded(null); else call.answeredByRemote(status.get()); })
                // A reader that has what it came for leaves before the end; one that leaves without an answer gave up.
                .doOnCancel(() -> {
                    if (status.get() == null || !scope.active()) call.cancelled(!scope.active());
                    else call.answeredByRemote(status.get());
                })
                // Above the revocation, which then ends it also when an Error out of the plugin's own operators, which Reactor lets
                // through, has left the exchange without a signal.
                .doFinally(signal -> scope.end())
                .takeUntilOther(scope.revoked())
                .concatWith(Flux.defer(() -> scope.active() ? Flux.empty() : Flux.error(PluginRefusal.revoked())));
        });
    }

    /** The method and the server. The path and the query stay out: they can name a person, and carry a credential. */
    private static String target(PluginEgressRequest request) {
        var url = request.url();
        String host = url.getHost() == null ? "" : url.getHost();
        return PluginApiRoutes.verb(request.method()) + " " + url.getScheme() + "://" + host + (url.getPort() < 0 ? "" : ":" + url.getPort());
    }

    private static String route(PluginEgressRequest request) {
        return request.accountId() != null ? "account" : request.proxyChannelId() != null ? "channel" : "direct";
    }
}
