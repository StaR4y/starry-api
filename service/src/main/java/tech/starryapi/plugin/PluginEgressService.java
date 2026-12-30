package tech.starryapi.plugin;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLHandshakeException;
import org.reactivestreams.Subscription;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.egress.AccountEgressTransport;
import tech.starryapi.egress.EgressException;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The HTTP client of plugins. It sends through the shared upstream client, which routes a request carrying an account (or a
 * proxy channel) the way that account's requests go: through the channel it is bound to, and never directly when it is bound
 * to one. A plugin that serves an account ({@code plugin://...}) reaches its remote service through this, so the
 * administrator's binding of the account still holds although the plugin, not the host, makes the call.
 *
 * <p>A failure before the answer's Head is a {@link PluginEgressException} with one of two fixed messages and a flag that says
 * whether the request may have been sent ({@link #neverSent}); what the failure was is its cause, for diagnostics. What the
 * egress itself refuses stays an {@link IllegalArgumentException}, and a failure after the Head is the transport's own. The
 * request is reported as not sent only for the failures {@link #neverSent} lists; any other failure is reported as "may have been
 * sent", although some of those requests never left.
 */
@Component
public class PluginEgressService implements PluginEgress {

    /** What a plugin is told when its request provably did not leave. No host, no URL, no credential: the cause has them. */
    static final String NOT_SENT = "The request did not reach the remote server.";
    /** What a plugin is told when it may have reached the remote server and no answer came back. */
    static final String MAY_BE_SENT = "The remote server gave no answer, and the request may have reached it.";

    /** The headers that frame a message or belong to one connection: the host sets them, whatever a plugin wrote. */
    private static final Set<String> FRAMING_HEADERS = Set.of(
        "host", "content-length", "transfer-encoding", "connection", "keep-alive", "upgrade", "te", "trailer");

    private final WebClient webClient;
    private final ProxyAccountRepository accounts;

    public PluginEgressService(@Qualifier("upstreamWebClient") WebClient webClient, ProxyAccountRepository accounts) {
        this.webClient = webClient;
        this.accounts = accounts;
    }

    /** A request the egress refuses: nothing was attempted, and it is the plugin's to correct. */
    private static final class Refusal extends IllegalArgumentException {
        Refusal(String message) {
            super(message);
        }
    }

    @Override
    public Flux<PluginWireEvent> exchange(PluginEgressRequest request) {
        return Flux.defer(() -> {
            URI url = request.url();
            String scheme = url.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return Flux.error(new Refusal("Only http and https URLs can be requested"));
            }
            if (url.getHost() == null) {
                return Flux.error(new Refusal("The URL has no host"));
            }
            AtomicBoolean answered = new AtomicBoolean();
            return account(request.accountId())
                .flatMapMany(route -> send(request, route.orElse(null), answered))
                // Whatever fails before the Head is told by the plugin's own type, with what is known of the request.
                .onErrorMap(error -> !answered.get() && !(error instanceof Refusal) && !(error instanceof PluginEgressException),
                    PluginEgressService::beforeTheHead);
        });
    }

    /** The account whose route is used: empty for a request that names none, an error for one that names an account that does not exist. */
    private Mono<Optional<ProxyAccountEntity>> account(String accountId) {
        if (accountId == null) {
            return Mono.just(Optional.empty());
        }
        return accounts.findByAccountId(accountId)
            .map(Optional::of)
            .switchIfEmpty(Mono.error(() -> new Refusal("The account does not exist")))
            // The account could not be looked up: nothing has been attempted, so nothing was sent.
            .onErrorMap(error -> !(error instanceof Refusal), error -> new PluginEgressException(NOT_SENT, false, error));
    }

    private Flux<PluginWireEvent> send(PluginEgressRequest request, ProxyAccountEntity account, AtomicBoolean answered) {
        UUID channel = account == null ? request.proxyChannelId() : null;
        WebClient.RequestBodySpec spec = webClient.method(HttpMethod.valueOf(request.method()))
            .uri(request.url())
            .headers(headers -> request.headers().forEach((name, values) -> {
                if (!FRAMING_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    headers.addAll(name, values);
                }
            }))
            .attributes(attributes -> {
                if (account != null) {
                    attributes.put(AccountEgressTransport.ACCOUNT, account);
                } else if (channel != null) {
                    attributes.put(AccountEgressTransport.CHANNEL, channel);
                }
            });
        byte[] body = request.body();
        WebClient.RequestHeadersSpec<?> ready = body.length == 0 ? spec : spec.bodyValue(body);
        return ready.exchangeToFlux(response -> {
            PluginWireEvent head = new PluginWireEvent.Head(response.statusCode().value(), headerMap(response.headers().asHttpHeaders()));
            // From here on the request was sent and answered: what fails is the answer's, and stays as it is.
            answered.set(true);
            return answer(head, response);
        });
    }

    /** The failure of a request before any answer, as a plugin is told of it. */
    private static PluginEgressException beforeTheHead(Throwable error) {
        boolean mayHaveBeenSent = !neverSent(error);
        return new PluginEgressException(mayHaveBeenSent ? MAY_BE_SENT : NOT_SENT, mayHaveBeenSent, error);
    }

    /**
     * Whether {@code error}, the failure of a request before any answer, proves that the request was not sent. Exactly these do,
     * anywhere in the cause chain: the route says so (an {@link EgressException} that was not sent, whatever its transport reported
     * underneath), a refused connection, no route to the host, a host that did not resolve, a connect timeout, no connection to be
     * had from the pool, a proxy that could not be connected to, an {@link SSLHandshakeException}, and a TLS handshake timeout.
     * Everything else may have come after the request was written and is reported as "may have been sent": a timeout or a reset
     * once the connection was there, a TLS failure that is not a handshake exception (a certificate that was refused is one, a
     * handshake cut off by a reset is not), and anything this does not know. It is the rule that
     * {@code UpstreamFailureClassifier.neverReachedUpstream} applies to the host's own requests and {@code EgressException} to its
     * proxy routes, so a plugin's failures are told the way the host's own are, which means that a request that never left may
     * still be reported as one that may have.
     */
    public static boolean neverSent(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof EgressException egress) {
                return !egress.requestMayHaveBeenSent();
            }
            String name = current.getClass().getSimpleName();
            if (current instanceof ConnectException
                || current instanceof UnknownHostException
                || current instanceof NoRouteToHostException
                || current instanceof SSLHandshakeException
                || current instanceof io.netty.handler.proxy.ProxyConnectException
                || name.equals("ConnectTimeoutException")
                || name.equals("SslHandshakeTimeoutException")
                || name.startsWith("PoolAcquire")) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) {
                break;
            }
            current = cause;
        }
        return false;
    }

    /**
     * The answer as events: the Head when the reader first asks, then the body as it arrives. The body is subscribed first and
     * owned by the stream, so a reader that goes away after the Head, or never asks for more, cancels it and so releases the
     * connection: the connection of a response whose body nobody subscribes to stays with it, and a few such readers use up the
     * pool.
     */
    private static Flux<PluginWireEvent> answer(PluginWireEvent head, ClientResponse response) {
        return Flux.create(sink -> {
            Relay relay = new Relay(sink, head);
            // The body is passed on as it arrives and each buffer is released as soon as its bytes are copied; the connection
            // is released when the plugin stops reading.
            response.bodyToFlux(DataBuffer.class)
                .doOnDiscard(DataBuffer.class, DataBufferUtils::release)
                .subscribe(relay);
            sink.onDispose(relay);
            try {
                sink.onRequest(relay::requested);
            } catch (Throwable readers) {
                // The Head goes out in there when it has been asked for. An Error out of the reader's code comes back this way, and
                // nobody disposes of the sink then.
                relay.dispose();
                throw readers;
            }
        }, FluxSink.OverflowStrategy.BUFFER);
    }

    /**
     * Takes the body of a response and gives it to a sink after the Head, asking the body for what the reader asked for and no
     * more. The Head is put out on the first request, and a body that ended before anyone asked (an empty one) ends the stream
     * only after it.
     */
    private static final class Relay extends BaseSubscriber<DataBuffer> {

        private final FluxSink<PluginWireEvent> sink;
        private final PluginWireEvent head;
        private final AtomicBoolean asked = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        /** What the reader asked for before the body's subscription had arrived. */
        private final AtomicLong early = new AtomicLong();
        private volatile boolean headOut;
        private volatile boolean bodyDone;
        private volatile Throwable bodyFailure;

        Relay(FluxSink<PluginWireEvent> sink, PluginWireEvent head) {
            this.sink = sink;
            this.head = head;
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            // Nothing is asked of the body by itself: only what the reader asks for after the Head.
            long wanted = early.getAndSet(0);
            if (wanted > 0) {
                subscription.request(wanted);
            }
        }

        @Override
        protected void hookOnNext(DataBuffer buffer) {
            try {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                sink.next(new PluginWireEvent.Data(bytes));
            } finally {
                DataBufferUtils.release(buffer);
            }
        }

        @Override
        protected void hookOnComplete() {
            bodyDone = true;
            finish();
        }

        @Override
        protected void hookOnError(Throwable error) {
            bodyFailure = error;
            bodyDone = true;
            finish();
        }

        /** The reader asked for {@code count} more events: the first is the Head, the rest are the body's. */
        void requested(long count) {
            long rest = count;
            if (asked.compareAndSet(false, true)) {
                sink.next(head);
                headOut = true;
                rest = count == Long.MAX_VALUE ? count : count - 1;
                // A body that ended while nobody had asked yet ends the stream now, after the Head.
                finish();
            }
            if (rest > 0) {
                want(rest);
            }
        }

        private void want(long count) {
            Subscription subscription = upstream();
            if (subscription != null) {
                subscription.request(count);
                return;
            }
            early.updateAndGet(current -> Operators.addCap(current, count));
            subscription = upstream();
            if (subscription != null) {
                // It arrived meanwhile: whichever of this and hookOnSubscribe gets the count asks for it, once.
                long wanted = early.getAndSet(0);
                if (wanted > 0) {
                    subscription.request(wanted);
                }
            }
        }

        private void finish() {
            if (headOut && bodyDone && closed.compareAndSet(false, true)) {
                Throwable failure = bodyFailure;
                if (failure != null) {
                    sink.error(failure);
                } else {
                    sink.complete();
                }
            }
        }
    }

    private static Map<String, List<String>> headerMap(HttpHeaders headers) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        headers.forEach(copy::put);
        return copy;
    }
}
