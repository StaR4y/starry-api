package tech.starryapi.plugin.sdk;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Full-trust developer API. This interface is not a sandbox or a permission boundary. */
public interface PluginContext {
    String pluginId();
    String configJson();
    Path dataDirectory();
    <T> T service(Class<T> apiType);
    Mono<ApiResult> request(String method, String relativePath, Map<String, String> headers, byte[] body);
    void log(Level level, String message);

    /** Feature discovery; manifest compatibility remains Starry-Plugin-Api: 1. */
    default String sdkVersion() { return "1.0"; }
    default Set<String> capabilities() { return Set.of(); }

    default <T> T service(String beanName, Class<T> apiType) {
        throw new UnsupportedOperationException("Named service lookup requires SDK 1.1");
    }

    default <T> Map<String, T> services(Class<T> apiType) {
        throw new UnsupportedOperationException("Service discovery requires SDK 1.1");
    }

    default PluginJson json() { throw new UnsupportedOperationException("JSON support requires SDK 1.1"); }

    /** Decodes the current load's immutable configuration snapshot. */
    default <T> T config(Class<T> type) { return json().read(configJson(), type); }

    /** Disposing the returned handle closes and unregisters the resource exactly once. */
    default Disposable manage(AutoCloseable resource) {
        throw new UnsupportedOperationException("Managed resources require SDK 1.1");
    }

    default PluginTasks tasks() { throw new UnsupportedOperationException("Managed tasks require SDK 1.1"); }

    /** Emits one response head followed by raw chunks, not parsed SSE events or complete UTF-8 strings. */
    default Flux<PluginHttpEvent> requestStream(String method, String path, Map<String, String> headers, byte[] body) {
        return Flux.error(new UnsupportedOperationException("Streaming HTTP requires SDK 1.1"));
    }

    /**
     * A structured entry of the runtime log. {@code event} names what happened in capital letters, digits and underscores
     * ({@code SYNC_FINISHED}), {@code message} is written for people, and {@code fields} are the values to search and compare
     * by; the host keeps the first 16. The host hides the credentials it recognises, which is a safety net: do not log them.
     */
    default void log(Level level, String event, String message, Map<String, ?> fields) {
        StringBuilder text = new StringBuilder(event == null ? "" : event);
        if (message != null && !message.isBlank()) text.append(text.isEmpty() ? "" : " ").append(message);
        if (fields != null) fields.forEach((name, value) -> text.append(text.isEmpty() ? "" : " ").append(name).append('=').append(value));
        log(level, text.toString());
    }

    /**
     * An entry about a failure. The host records the class of the exception, the classes of its causes and its stack frames,
     * and never its message, which can carry what a remote service or a user sent.
     */
    default void log(Level level, String event, String message, Throwable failure) {
        Map<String, ?> fields = failure == null ? Map.of() : Map.of("exception", failure.getClass().getName());
        log(level, event, message, fields);
    }

    enum Level { DEBUG, INFO, WARN, ERROR }

    record ApiResult(int status, Map<String, String> headers, byte[] body) {}
}
