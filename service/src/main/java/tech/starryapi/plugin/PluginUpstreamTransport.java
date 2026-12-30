package tech.starryapi.plugin;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.reactive.AbstractClientHttpRequest;
import org.springframework.http.client.reactive.AbstractClientHttpResponse;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.client.reactive.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeFunctions;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.util.UriUtils;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.Context;
import tech.starryapi.config.HttpClientConfig;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * Answers {@code plugin://<owner>/<accountId>/...} requests of the shared upstream {@code WebClient} without a network: the
 * request is encoded into bytes by Spring's own codecs, handed to the plugin registered as {@code <owner>}, and the events it
 * answers with are read back by Spring's own codecs as the response. Callers (the upstream clients, the account tests) are
 * written for a WebClient and never know the difference.
 *
 * <p>It stands in front of the account egress filter: a plugin-served account is not routed through a proxy channel by the
 * host (a plugin that talks to a remote server uses {@code PluginEgress}, which does).
 *
 * <p>Failures say what is known of the request, the way the egress filter's do ({@link EgressException}): nothing was
 * handed to a plugin that is not there, so the request can go to another account; once a plugin has it, it may have been
 * answered, so it is not sent again. The one failure of a plugin that says otherwise is a {@link PluginEgressException}
 * that proves, before any answer, that the plugin's own request to a remote server never left: that request can go to
 * another account.
 *
 * <p>A call lasts as long as the registration of the plugin it was handed to: when the plugin is stopped, reloaded, removed
 * or replaces its upstream, the plugin's flux is cancelled and the request fails, whether its answer had begun or not (it may
 * have been answered, so it is not sent again). Calls are counted per plugin, so that the runtime can wait for them to end
 * before it unloads the plugin's classes: a call is counted before the plugin's code is entered and ended on every way out of it,
 * and a call that starts after its registration is over never enters the plugin's code.
 *
 * <p>What a plugin's code throws or returns that is no answer fails the request at once, and the call ends with it: an exception
 * of {@code handle()}, a null flux, and what the flux throws while it is subscribed or asked for events, including the errors
 * Reactor takes for fatal and rethrows out of its operators ({@link LinkageError} such as {@code NoClassDefFoundError},
 * {@link StackOverflowError}), and {@link AssertionError}. What the flux throws on a thread of its own, long after, reaches no one
 * here: the request then fails when the timeout does, and that ends the call as well.
 */
@Component
public class PluginUpstreamTransport {

    static final String SCHEME = "plugin";
    /** The most a request body may hold. The proxy refuses far smaller bodies before one gets this far; this is the net below it. */
    static final long MAX_REQUEST_BODY_BYTES = 64L * 1024 * 1024;

    private final PluginUpstreamHub hub;
    private final Duration timeout;
    private final long maxRequestBodyBytes;
    private final ExchangeFunction exchange;

    /** With the codecs of the shared upstream client, and its request timeout as the longest silence from a plugin. */
    @Autowired
    public PluginUpstreamTransport(PluginUpstreamHub hub, ProxyProperties properties,
                                   ObjectProvider<CodecCustomizer> codecCustomizers) {
        this(hub, HttpClientConfig.upstreamStrategies(codecCustomizers), properties.getRequestTimeout());
    }

    public PluginUpstreamTransport(PluginUpstreamHub hub, ExchangeStrategies strategies, Duration timeout) {
        this(hub, strategies, timeout, MAX_REQUEST_BODY_BYTES);
    }

    PluginUpstreamTransport(PluginUpstreamHub hub, ExchangeStrategies strategies, Duration timeout, long maxRequestBodyBytes) {
        this.hub = hub;
        this.timeout = timeout;
        this.maxRequestBodyBytes = maxRequestBodyBytes;
        this.exchange = ExchangeFunctions.create(new Connector(), strategies);
    }

    /** A request whose URL scheme is {@code plugin} (in any case) is answered here; any other goes on to the next filter untouched. */
    public ExchangeFilterFunction filter() {
        return (request, next) -> isPluginUrl(request.url()) ? answer(request) : next.exchange(request);
    }

    private static boolean isPluginUrl(URI url) {
        return url != null && SCHEME.equalsIgnoreCase(url.getScheme());
    }

    private Mono<ClientResponse> answer(ClientRequest request) {
        // The exchange function wraps what a connector fails with; the failure itself is what callers look for.
        return exchange.exchange(request).onErrorMap(WebClientRequestException.class,
            error -> error.getCause() instanceof EgressException egress ? egress : error);
    }

    /** Where a {@code plugin://} URL points: the plugin, the account and what the plugin is asked for. */
    private record Target(String owner, String accountId, String path, String query) {

        /** @throws EgressException when the URL names no plugin or no account: there is nobody to ask, and nothing was sent */
        static Target of(URI uri) {
            String owner = uri.getRawAuthority();
            String rawPath = uri.getRawPath();
            if (owner == null || owner.isBlank() || rawPath == null || rawPath.length() < 2 || rawPath.charAt(0) != '/') {
                throw unavailable(null);
            }
            int slash = rawPath.indexOf('/', 1);
            String segment = slash < 0 ? rawPath.substring(1) : rawPath.substring(1, slash);
            if (segment.isEmpty()) {
                throw unavailable(null);
            }
            String accountId;
            try {
                accountId = UriUtils.decode(segment, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException malformed) {
                throw unavailable(malformed);
            }
            if (accountId.isBlank()) {
                throw unavailable(null);
            }
            return new Target(owner, accountId, slash < 0 ? "/" : rawPath.substring(slash), uri.getRawQuery());
        }
    }

    private static EgressException unavailable(Throwable cause) {
        return EgressException.notSent(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE, cause);
    }

    private static EgressException failed(Throwable cause, boolean requestMayHaveBeenSent) {
        return requestMayHaveBeenSent
            ? EgressException.maybeSent(EgressFailure.PLUGIN_UPSTREAM_FAILED, cause)
            : EgressException.notSent(EgressFailure.PLUGIN_UPSTREAM_FAILED, cause);
    }

    private final class Connector implements ClientHttpConnector {

        @Override
        public Mono<ClientHttpResponse> connect(HttpMethod method, URI uri,
                                                Function<? super ClientHttpRequest, Mono<Void>> requestCallback) {
            return Mono.defer(() -> {
                Target target = Target.of(uri);
                // Nobody to ask: say so before the body is encoded for nothing.
                if (hub.byOwner(target.owner()).isEmpty()) {
                    return Mono.error(unavailable(null));
                }
                BufferedRequest request = new BufferedRequest(method, uri);
                return requestCallback.apply(request).then(Mono.defer(() -> dispatch(request, target)));
            });
        }

        private Mono<ClientHttpResponse> dispatch(BufferedRequest request, Target target) {
            // Looked up again: the plugin may have been stopped while the body was being encoded.
            PluginUpstreamHub.Entry entry = hub.byOwner(target.owner()).orElse(null);
            if (entry == null) {
                return Mono.error(unavailable(null));
            }
            // The request goes to the plugin once and nothing here keeps it: an answer that stays open for minutes holds no copy of it.
            AtomicReference<PluginUpstreamRequest> handover = new AtomicReference<>(new PluginUpstreamRequest(
                target.accountId(), request.getMethod().name(), target.path(), target.query(), request.headersByName(), request.takeBody()));
            return respond(answer(entry, handover));
        }
    }

    /**
     * What the plugin answers, as events, for as long as its registration lasts: the call is counted, and when the registration
     * is over the plugin's flux is cancelled and the request fails.
     */
    private Flux<PluginWireEvent> answer(PluginUpstreamHub.Entry entry, AtomicReference<PluginUpstreamRequest> handover) {
        if (entry.lifetime().isOver()) {
            return Flux.error(unavailable(null));
        }
        AtomicBoolean answered = new AtomicBoolean();
        AtomicBoolean finished = new AtomicBoolean();
        Flux<PluginWireEvent> events = Flux.<PluginWireEvent, PluginUpstreamHub.Call>using(
                () -> {
                    PluginUpstreamHub.Call call = hub.startCall(entry.owner());
                    if (entry.lifetime().isOver()) {
                        // Counted first and looked at after: a registration that is over by now was over before the runtime could
                        // have found no call open, so the plugin's code is not entered, whatever became of it since the check above.
                        call.end();
                        throw unavailable(null);
                    }
                    return call;
                },
                call -> {
                    PluginUpstreamRequest wire = handover.getAndSet(null);
                    return wire == null
                        ? Flux.<PluginWireEvent>error(failed(new IllegalStateException("The request was handed over before"), false))
                        : invoke(entry.upstream(), wire);
                },
                PluginUpstreamHub.Call::end)
            // subscribeOn: handle() runs on a thread that may block, so a plugin that reads a file there does not stall an event loop.
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(timeout)
            // A first event is the Head: the plugin has answered, and the request was sent whatever comes after.
            .doOnNext(event -> answered.set(true))
            // The plugin has the request from here on; whatever goes wrong, it may have been answered, but for a failure that
            // proves, before any answer, that the request it made to a remote server never left.
            .onErrorMap(error -> !(error instanceof EgressException), error -> failed(error, answered.get() || mayHaveBeenSent(error)))
            .doOnTerminate(() -> finished.set(true));
        return events
            .takeUntilOther(entry.lifetime().whenOver())
            // The registration ended before the plugin's flux did (one that ended by itself is not an interrupted answer).
            .concatWith(Flux.defer(() -> finished.get()
                ? Flux.<PluginWireEvent>empty()
                : Flux.<PluginWireEvent>error(failed(new IllegalStateException("The plugin was stopped while it answered"), true))));
    }

    /**
     * The plugin's answer, or a failed one. What a plugin's code throws when it is half unloaded or broken ({@link LinkageError},
     * {@link StackOverflowError}, {@link AssertionError}), when it is asked for the answer and when its flux is subscribed or asked
     * for events, and a null flux, are a failure of this request and no more. Reactor takes the first two for fatal and throws them
     * out of the subscription, where nothing would end the call or tell the request: it would hang until the timeout, and the
     * plugin could not be stopped until the call was ended, so the flux is subscribed through {@link GuardedFlux}.
     */
    private static Flux<PluginWireEvent> invoke(PluginUpstream upstream, PluginUpstreamRequest wire) {
        try {
            Flux<PluginWireEvent> events = upstream.handle(wire);
            return events == null
                ? Flux.<PluginWireEvent>error(failed(new IllegalStateException("The plugin answered with nothing"), true))
                : new GuardedFlux(events);
        } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError failure) {
            return Flux.error(failed(failure, mayHaveBeenSent(failure)));
        }
    }

    /** The plugin's flux, which can be subscribed to and asked for events without anything the plugin's code throws leaving the call. */
    private static final class GuardedFlux extends Flux<PluginWireEvent> {

        private final Flux<PluginWireEvent> plugin;

        GuardedFlux(Flux<PluginWireEvent> plugin) {
            this.plugin = plugin;
        }

        @Override
        public void subscribe(CoreSubscriber<? super PluginWireEvent> actual) {
            Guard guard = new Guard(actual);
            try {
                plugin.subscribe(guard);
            } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError failure) {
                guard.fail(failure);
            }
        }
    }

    /**
     * Stands between the plugin's flux and the rest of the call. When the plugin's code throws while it is subscribed or asked for
     * events, the flux is cancelled and the call fails with a {@link EgressFailure#PLUGIN_UPSTREAM_FAILED} (the plugin has the
     * request); when it throws on being cancelled, the call is cancelled all the same. Every way out of the call goes through
     * {@code Flux.using}, which ends it counted.
     */
    private static final class Guard implements CoreSubscriber<PluginWireEvent>, Subscription {

        private final CoreSubscriber<? super PluginWireEvent> actual;
        private volatile Subscription upstream;
        private final AtomicBoolean done = new AtomicBoolean();

        Guard(CoreSubscriber<? super PluginWireEvent> actual) {
            this.actual = actual;
        }

        @Override
        public Context currentContext() {
            return actual.currentContext();
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            if (upstream != null || done.get()) {
                // A second subscription (Reactor adds an empty one when a subscribe throws), or one after the call has failed.
                cancelQuietly(subscription);
                return;
            }
            upstream = subscription;
            actual.onSubscribe(this);
        }

        @Override
        public void onNext(PluginWireEvent event) {
            if (!done.get()) {
                actual.onNext(event);
            }
        }

        @Override
        public void onError(Throwable error) {
            if (done.compareAndSet(false, true)) {
                actual.onError(error);
            }
        }

        @Override
        public void onComplete() {
            if (done.compareAndSet(false, true)) {
                actual.onComplete();
            }
        }

        @Override
        public void request(long count) {
            try {
                upstream.request(count);
            } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError failure) {
                fail(failure);
            }
        }

        @Override
        public void cancel() {
            done.set(true);
            Subscription subscription = upstream;
            if (subscription != null) {
                cancelQuietly(subscription);
            }
        }

        /** Ends the call with a failure: the flux is cancelled and the downstream hears of it once, whether it was subscribed or not. */
        void fail(Throwable failure) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            EgressException error = failed(failure, mayHaveBeenSent(failure));
            Subscription subscription = upstream;
            if (subscription == null) {
                Operators.error(actual, error);
                return;
            }
            cancelQuietly(subscription);
            actual.onError(error);
        }

        private static void cancelQuietly(Subscription subscription) {
            try {
                subscription.cancel();
            } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError broken) {
                // The plugin is broken: what it says to being cancelled must not keep the call from ending, which a throw would.
            }
        }
    }

    /**
     * Whether the request a plugin made to a remote server may have reached it: false only for a failure that carries a
     * {@link PluginEgressException} saying it did not. Any other failure of a plugin may have come after it had the request served.
     */
    private static boolean mayHaveBeenSent(Throwable error) {
        PluginEgressException egress = PluginEgressException.find(error);
        return egress == null || egress.requestMayHaveBeenSent();
    }

    /**
     * The answer: a Head first, which becomes the status line and headers, and then Data chunks, which become the body as they
     * come. The response is delivered at the Head; the rest of the events stay subscribed for whoever reads the body (and
     * are cancelled when that reader cancels). A stream that ends before a Head, or begins with anything else, has no answer.
     */
    private static Mono<ClientHttpResponse> respond(Flux<PluginWireEvent> events) {
        return events.<ClientHttpResponse>switchOnFirst((first, all) -> {
            if (first.isOnError()) {
                return Mono.error(first.getThrowable());
            }
            if (!first.hasValue()) {
                return Mono.error(failed(new IllegalStateException("The plugin answered with nothing"), true));
            }
            if (!(first.get() instanceof PluginWireEvent.Head head)) {
                return Mono.error(failed(new IllegalStateException("The plugin answered without a status line"), true));
            }
            HttpStatusCode status;
            try {
                status = HttpStatusCode.valueOf(head.status());
            } catch (IllegalArgumentException invalid) {
                return Mono.error(failed(invalid, true));
            }
            HttpHeaders headers = new HttpHeaders();
            head.headers().forEach(headers::addAll);
            Flux<DataBuffer> body = all.skip(1).handle((event, sink) -> {
                if (event instanceof PluginWireEvent.Data data) {
                    sink.next(DefaultDataBufferFactory.sharedInstance.wrap(data.bytes()));
                } else {
                    sink.error(failed(new IllegalStateException("The plugin sent a second status line"), true));
                }
            });
            return Mono.just(new PluginResponse(status, HttpHeaders.readOnlyHttpHeaders(headers), body));
            // false: the Head completes the answer, and the body is still to be read from the same events afterwards.
        }, false).single();
    }

    private static final class PluginResponse extends AbstractClientHttpResponse {

        PluginResponse(HttpStatusCode status, HttpHeaders headers, Flux<DataBuffer> body) {
            super(status, headers, new LinkedMultiValueMap<>(), body);
        }
    }

    /** The request as a plugin takes it: the bytes the codecs wrote, up to the limit, and the headers they and the caller set. */
    private final class BufferedRequest extends AbstractClientHttpRequest {

        private final HttpMethod method;
        private final URI uri;
        /** The chunks the codecs wrote, as they came: the body is made of them once, at its exact size, when it is taken. */
        private List<byte[]> parts = new ArrayList<>();
        private long size;

        BufferedRequest(HttpMethod method, URI uri) {
            this.method = method;
            this.uri = uri;
        }

        @Override
        public HttpMethod getMethod() {
            return method;
        }

        @Override
        public URI getURI() {
            return uri;
        }

        @Override
        public DataBufferFactory bufferFactory() {
            return DefaultDataBufferFactory.sharedInstance;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getNativeRequest() {
            return (T) this;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> chunks) {
            // The commit actions of a request are kept for as long as the request is, which is as long as an answer that stays
            // open: they hold the chunks only until these are collected, and not the buffers the codec made of the whole body.
            AtomicReference<Publisher<? extends DataBuffer>> pending = new AtomicReference<>(chunks);
            return doCommit(() -> collect(pending));
        }

        @Override
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> chunkGroups) {
            AtomicReference<Publisher<? extends DataBuffer>> pending = new AtomicReference<>(Flux.from(chunkGroups).concatMap(Flux::from));
            return doCommit(() -> collect(pending));
        }

        @Override
        public Mono<Void> setComplete() {
            return doCommit();
        }

        @Override
        protected void applyHeaders() {
            // Nothing to apply: the headers are read from getHeaders() once the body is written.
        }

        @Override
        protected void applyCookies() {
            // A cookie of the request goes in the Cookie header like a browser's, where the plugin finds it with the others.
            List<String> pairs = new ArrayList<>();
            for (List<HttpCookie> cookies : getCookies().values()) {
                cookies.forEach(cookie -> pairs.add(cookie.getName() + "=" + cookie.getValue()));
            }
            if (!pairs.isEmpty()) {
                getHeaders().add(HttpHeaders.COOKIE, String.join("; ", pairs));
            }
        }

        private Mono<Void> collect(AtomicReference<Publisher<? extends DataBuffer>> pending) {
            Publisher<? extends DataBuffer> chunks = pending.getAndSet(null);
            if (chunks == null) {
                return Mono.empty();
            }
            return Flux.from(chunks)
                .doOnNext(buffer -> {
                    try {
                        int length = buffer.readableByteCount();
                        if (size + length > maxRequestBodyBytes) {
                            // Nothing has gone to the plugin: it can not be said to have been asked.
                            throw failed(new IllegalStateException("The request body is larger than " + maxRequestBodyBytes + " bytes"), false);
                        }
                        byte[] bytes = new byte[length];
                        buffer.read(bytes);
                        parts.add(bytes);
                        size += length;
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .doOnDiscard(DataBuffer.class, DataBufferUtils::release)
                .then();
        }

        /** The body as one array of exactly its length, handed over once: the request keeps nothing of it. */
        byte[] takeBody() {
            List<byte[]> taken = parts;
            long length = size;
            parts = new ArrayList<>(0);
            size = 0;
            if (taken.isEmpty()) {
                return new byte[0];
            }
            if (taken.size() == 1) {
                return taken.getFirst();
            }
            byte[] body = new byte[Math.toIntExact(length)];
            int at = 0;
            for (byte[] part : taken) {
                System.arraycopy(part, 0, body, at, part.length);
                at += part.length;
            }
            return body;
        }

        /** The headers as the plugin gets them: one entry per name, lower case, the values as they were set. */
        Map<String, List<String>> headersByName() {
            Map<String, List<String>> byName = new LinkedHashMap<>();
            getHeaders().forEach((name, values) ->
                byName.computeIfAbsent(name.toLowerCase(Locale.ROOT), key -> new ArrayList<>()).addAll(values));
            return byName;
        }
    }
}
