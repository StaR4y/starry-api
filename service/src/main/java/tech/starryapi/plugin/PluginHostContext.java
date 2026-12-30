package tech.starryapi.plugin;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Duration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tech.starryapi.admin.AdminSessionService;
import tech.starryapi.admin.AdminUserRepository;
import tech.starryapi.admin.AdminUserEntity;
import tech.starryapi.plugin.sdk.PluginContext;
import tech.starryapi.plugin.sdk.PluginHttpEvent;
import tech.starryapi.plugin.sdk.PluginJson;
import tech.starryapi.plugin.sdk.PluginTasks;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginUpstreamRegistry;
import tech.starryapi.proxy.PromptInjectionRegistry;
import tools.jackson.databind.ObjectMapper;

final class PluginHostContext implements PluginContext {
    /** The version of the plugin SDK this host implements. */
    static final String SDK_VERSION = "1.2";
    private static final Set<String> HOP_HEADERS = Set.of("host", "content-length", "connection", "transfer-encoding",
        "upgrade", "proxy-authorization", "x-admin-token", "cookie");
    private final PluginStore.Installed plugin;
    private final ApplicationContext host;
    private final PluginStore store;
    private final PluginLogs logs;
    private final PluginApiObserver observer;
    private final Path data;
    private final URI base;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final Sinks.Empty<Void> revoked = Sinks.empty();
    /** The plugin's requests to servers outside have an end of their own, after that of the SDK. */
    private final AtomicBoolean egressOpen = new AtomicBoolean(true);
    private final Sinks.Empty<Void> egressClosed = Sinks.empty();
    private final Object requestsLock = new Object();
    private final Map<String, AdminSessionService> sessions = new HashMap<>();
    /** The views of host beans this plugin was given, one per bean: what it registered through one it can unregister through another. */
    private final Map<Object, Object> views = new IdentityHashMap<>();
    private int activeRequests;
    private final PluginJsonCodec json;
    private final PluginResourceScope resources;
    private final PluginTaskScheduler tasks;
    private final WebClient client = WebClient.builder()
        .codecs(c -> c.defaultCodecs().maxInMemorySize(8 * 1024 * 1024)).build();

    PluginHostContext(PluginStore.Installed plugin, ApplicationContext host, PluginStore store,
                      PluginLogs logs, PluginApiObserver observer, Path data, URI base, ObjectMapper mapper) {
        this.plugin = plugin;
        this.host = host;
        this.store = store;
        this.logs = logs;
        this.observer = observer;
        this.data = data;
        this.base = base;
        this.json = new PluginJsonCodec(mapper, this::requireActive);
        this.resources = new PluginResourceScope(plugin.id(), logs, active::get);
        this.tasks = new PluginTaskScheduler(plugin.id(), logs, active::get);
    }

    /**
     * Ends the SDK for the plugin, with the calls it has under way. What it sends to servers outside goes on until {@link #revoke}: a
     * stop callback that runs after this can still bring to an end what it must not leave half done.
     */
    void deactivate() {
        synchronized (requestsLock) {
            if (!active.compareAndSet(true, false)) return;
            sessions.forEach((token, service) -> {
                service.invalidateSession(token);
                observer.sessionClosed(token);
            });
        }
        tasks.close();
        revoked.tryEmitEmpty();
    }

    /** Takes back all the plugin was given, when its stop callback has run. */
    void revoke() {
        deactivate();
        resources.close();
        closeEgress();
    }

    /** The same for a plugin that can not be stopped; what it registered to be closed is left as it is. */
    void cutOff() {
        deactivate();
        closeEgress();
    }

    private void closeEgress() {
        synchronized (requestsLock) {
            if (!egressOpen.compareAndSet(true, false)) return;
        }
        egressClosed.tryEmitEmpty();
    }

    PluginCleanupReport cleanup(Duration grace) throws InterruptedException {
        long end = System.nanoTime() + grace.toNanos();
        revoke();
        boolean terminated = tasks.awaitStopped(remaining(end));
        resources.awaitIdle(remaining(end));
        synchronized (requestsLock) {
            while (activeRequests > 0 && System.nanoTime() < end) {
                TimeUnit.NANOSECONDS.timedWait(requestsLock, Math.max(1, end - System.nanoTime()));
            }
            return new PluginCleanupReport(resources.failures(), resources.pending(), terminated, activeRequests);
        }
    }

    private static Duration remaining(long end) { return Duration.ofNanos(Math.max(0, end - System.nanoTime())); }
    void stopTasks() { tasks.close(); }
    /** Whether the plugin has the SDK. */
    boolean active() { return active.get(); }
    private void requireActive() { if (!active.get()) throw PluginRefusal.revoked(); }
    @Override public String pluginId() { return plugin.id(); }
    @Override public String configJson() { requireActive(); return plugin.config(); }
    @Override public Path dataDirectory() { requireActive(); return data; }
    @Override public String sdkVersion() { return SDK_VERSION; }
    @Override public Set<String> capabilities() {
        return Set.of("json", "service-discovery", "managed-resources", "managed-tasks", "http-stream", "structured-log");
    }
    @Override public PluginJson json() { requireActive(); return json; }
    @Override public PluginTasks tasks() { requireActive(); return tasks; }
    @Override public Disposable manage(AutoCloseable resource) { return resources.add(resource); }

    @Override public <T> T service(Class<T> apiType) {
        return observer.run(lookup("PluginContext.service", apiType), () -> {
            requireActive();
            return forPlugin(apiType, host.getBean(apiType));
        });
    }

    @Override public <T> T service(String beanName, Class<T> apiType) {
        return observer.run(lookup("PluginContext.service", apiType), () -> {
            requireActive();
            return forPlugin(apiType, host.getBean(beanName, apiType));
        });
    }

    @Override public <T> Map<String, T> services(Class<T> apiType) {
        return observer.run(lookup("PluginContext.services", apiType), () -> {
            requireActive();
            Map<String, T> found = new LinkedHashMap<>();
            host.getBeansOfType(apiType).forEach((name, bean) -> {
                Object view = viewOf(bean);
                if (view == null) found.put(name, bean);
                else if (apiType.isInstance(view)) found.put(name, apiType.cast(view));
            });
            return Map.copyOf(found);
        });
    }

    private PluginApiObserver.Call lookup(String operation, Class<?> apiType) {
        return observer.call(PluginAuditEntry.Action.SERVICE, operation, apiType.getName(), Map.of(), false);
    }

    /**
     * What a lookup hands a plugin. The host's table of upstreams, its list of prompt injections and its outbound HTTP are given as
     * the plugin's own view of them, for any type the view can stand in for, and as nothing for a type it can not: the bean itself
     * would let the plugin act under another plugin's name, escape the revocation that goes by its id, and leave no trace. Any other
     * bean is the bean.
     */
    private <T> T forPlugin(Class<T> apiType, T bean) {
        Object view = viewOf(bean);
        if (view == null) return bean;
        if (!apiType.isInstance(view)) {
            throw new IllegalArgumentException(apiType.getName() + " is available to a plugin by its interface only");
        }
        return apiType.cast(view);
    }

    /** The plugin's view of a bean that has one, or null. */
    private Object viewOf(Object bean) {
        if (!(bean instanceof PluginUpstreamRegistry || bean instanceof PromptInjectionRegistry || bean instanceof PluginEgress)) return null;
        synchronized (views) {
            return views.computeIfAbsent(bean, host -> switch (host) {
                case PluginUpstreamRegistry registry -> new PluginUpstreamRegistryView(registry, plugin.id(), active::get, observer);
                case PromptInjectionRegistry registry -> new PromptInjectionRegistryView(registry, plugin.id(), active::get, observer);
                default -> new PluginEgressView((PluginEgress) host, observer, egressScope);
            });
        }
    }

    private final PluginEgressView.Scope egressScope = new PluginEgressView.Scope() {
        @Override public void begin() { beginRequest(egressOpen); }
        @Override public void end() { endRequest(); }
        @Override public boolean active() { return egressOpen.get(); }
        @Override public Mono<Void> revoked() { return whenEnded(egressClosed); }
    };

    /** What the plugin has put on the request path of the host. */
    List<String> provides() {
        List<String> provides = new ArrayList<>();
        synchronized (views) {
            if (views.values().stream().anyMatch(view -> view instanceof PluginUpstreamRegistryView own && !own.isEmpty())) provides.add("UPSTREAM");
            if (views.values().stream().anyMatch(view -> view instanceof PromptInjectionRegistryView own && !own.isEmpty())) {
                provides.add("PROMPT_INJECTION");
            }
        }
        return provides;
    }

    @Override public Mono<ApiResult> request(String method, String relativePath, Map<String, String> headers, byte[] body) {
        return Mono.defer(() -> {
            var call = begin(PluginAuditEntry.Action.HTTP_REQUEST, method, relativePath);
            var status = new AtomicReference<Integer>();
            return bufferedRequest(method, relativePath, headers, body, status)
                .doOnNext(result -> call.answered(result.status()))
                .doOnError(failure -> call.failed(status.get(), failure))
                .doOnCancel(() -> left(call, status.get()));
        });
    }

    /**
     * Counts a request as running; {@link #endRequest} follows once: above the end of the SDK, so that this ends it also when an Error
     * out of the plugin's own operators, which Reactor lets through, has left the request without a signal. One that is refused here is
     * written down, too.
     */
    private PluginApiObserver.Call begin(PluginAuditEntry.Action action, String method, String path) {
        var call = observer.http(action, method, withoutQuery(path));
        try {
            beginRequest(active);
            call.begun();
            return call;
        } catch (RuntimeException refusal) {
            call.failed(refusal);
            throw refusal;
        }
    }

    /** The plugin does not wait for the end. When it has been answered it has what it came for; without an answer it gave up. */
    private void left(PluginApiObserver.Call call, Integer status) {
        if (status == null || !active.get()) call.cancelled(!active.get());
        else call.answered(status);
    }

    /** @param status is told the status as soon as there is one, whatever becomes of the body and whether anybody asks for it */
    private Mono<ApiResult> bufferedRequest(String method, String relativePath, Map<String, String> headers, byte[] body,
                                            AtomicReference<Integer> status) {
        return Mono.defer(() -> {
            requireActive();
            URI relative = localPath(relativePath);
            return rootIdentity().flatMap(root -> {
                AdminSessionService sessions = host.getBean(AdminSessionService.class);
                return Mono.using(() -> createSession(sessions, root), token -> {
                    requireActive();
                    return requestSpec(method, relative, headers, body, token)
                        .exchangeToMono(response -> {
                            status.set(response.statusCode().value());
                            return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0])
                                .map(bytes -> new ApiResult(response.statusCode().value(),
                                    Map.copyOf(response.headers().asHttpHeaders().toSingleValueMap()), bytes));
                        });
                }, this::releaseSession)
                    .timeout(java.time.Duration.ofSeconds(60));
            });
        }).doFinally(signal -> endRequest()).takeUntilOther(whenEnded(revoked)).switchIfEmpty(Mono.defer(() -> {
            requireActive();
            return Mono.empty();
        }));
    }

    @Override public Flux<PluginHttpEvent> requestStream(String method, String path, Map<String, String> headers, byte[] body) {
        return Flux.defer(() -> {
            var call = begin(PluginAuditEntry.Action.HTTP_STREAM, method, path);
            var status = new AtomicReference<Integer>();
            return streamingRequest(method, path, headers, body, status)
                .doOnError(failure -> call.failed(status.get(), failure))
                .doOnComplete(() -> { if (status.get() == null) call.succeeded(null); else call.answered(status.get()); })
                .doOnCancel(() -> left(call, status.get()));
        });
    }

    private Flux<PluginHttpEvent> streamingRequest(String method, String path, Map<String, String> headers, byte[] body,
                                                   AtomicReference<Integer> status) {
        return Flux.defer(() -> {
            requireActive();
            URI relative = localPath(path);
            return rootIdentity().flatMapMany(root -> {
                AdminSessionService sessions = host.getBean(AdminSessionService.class);
                return Flux.using(() -> createSession(sessions, root), token -> {
                    requireActive();
                    return requestSpec(method, relative, headers, body, token).exchangeToFlux(response -> {
                        status.set(response.statusCode().value());
                        var head = new PluginHttpEvent.Head(response.statusCode().value(), headerMap(response.headers().asHttpHeaders()));
                        return Flux.<PluginHttpEvent>just(head).concatWith(response.bodyToFlux(DataBuffer.class)
                            .map(buffer -> {
                                try {
                                    byte[] bytes = new byte[buffer.readableByteCount()];
                                    buffer.read(bytes);
                                    return (PluginHttpEvent) new PluginHttpEvent.Data(bytes);
                                } finally { DataBufferUtils.release(buffer); }
                            }).doOnDiscard(DataBuffer.class, DataBufferUtils::release));
                    });
                }, this::releaseSession);
            }).timeout(java.time.Duration.ofSeconds(60));
        }).doFinally(signal -> endRequest()).takeUntilOther(whenEnded(revoked)).concatWith(Flux.defer(() -> {
            requireActive();
            return Flux.empty();
        }));
    }

    // HttpHeaders stopped being a Map in Spring Framework 7; PluginHttpEvent.Head wants a plain multi-value map.
    private static Map<String, List<String>> headerMap(HttpHeaders headers) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        headers.forEach(copy::put);
        return copy;
    }

    private static Mono<Void> whenEnded(Sinks.Empty<Void> end) {
        // A completion notifier cancels upstream before we expose the revocation error downstream.
        return end.asMono().publishOn(Schedulers.boundedElastic());
    }

    /** @param allowed whether the plugin can still make requests of this kind */
    private void beginRequest(AtomicBoolean allowed) {
        synchronized (requestsLock) {
            if (!allowed.get()) throw PluginRefusal.revoked();
            activeRequests++;
        }
    }

    private void endRequest() {
        synchronized (requestsLock) { activeRequests--; requestsLock.notifyAll(); }
    }

    private String createSession(AdminSessionService service, AdminUserEntity root) {
        synchronized (requestsLock) {
            requireActive();
            String token = service.create(root).token();
            sessions.put(token, service);
            observer.sessionOpened(token);
            return token;
        }
    }

    private void releaseSession(String token) {
        synchronized (requestsLock) {
            var service = sessions.remove(token);
            if (service != null) service.invalidateSession(token);
            observer.sessionClosed(token);
        }
    }

    private Mono<AdminUserEntity> rootIdentity() {
        return store.security().flatMap(state -> {
            requireActive();
            if (!state.enabled()) return Mono.error(new PluginRefusal("DEVELOPER_MODE_DISABLED", "Developer mode is disabled"));
            return host.getBean(AdminUserRepository.class).findApplicationRoot()
                .filter(root -> Boolean.TRUE.equals(root.getEnabled()) && !Boolean.TRUE.equals(root.getFirstLogin()))
                .switchIfEmpty(Mono.error(() -> new PluginRefusal("ROOT_UNAVAILABLE", "Root identity unavailable")));
        });
    }

    private WebClient.RequestHeadersSpec<?> requestSpec(String method, URI relative, Map<String, String> headers, byte[] body, String token) {
        return client.method(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)))
            .uri(base.resolve(relative)).headers(h -> {
                h.setBearerAuth(token);
                h.set("Content-Type", "application/json");
                if (headers != null) headers.forEach((name, value) -> {
                    if (!HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) h.set(name, value);
                });
            }).bodyValue(body == null ? new byte[0] : body);
    }

    private static URI localPath(String path) {
        URI relative = URI.create(path);
        if (!path.startsWith("/") || path.startsWith("//") || relative.isAbsolute()
            || relative.getRawAuthority() != null || relative.getRawFragment() != null || path.contains("\\")) {
            throw new IllegalArgumentException("Only same-host absolute paths are accepted");
        }
        return relative;
    }

    /** The path of what a plugin asked for, also when it is not one: what the audit names a refused call by. */
    private static String withoutQuery(String path) {
        return path == null ? "" : path.split("[?#]", 2)[0];
    }

    @Override public void log(Level level, String message) {
        logs.add(plugin.id(), level == null ? Level.INFO : level, message);
    }

    @Override public void log(Level level, String event, String message, Map<String, ?> fields) {
        logs.plugin(plugin.id(), level, event, message, fields, null);
    }

    @Override public void log(Level level, String event, String message, Throwable failure) {
        logs.plugin(plugin.id(), level, event, message, Map.of(), failure);
    }
}
