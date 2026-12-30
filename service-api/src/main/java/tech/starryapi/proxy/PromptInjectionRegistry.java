package tech.starryapi.proxy;

import java.util.List;

/**
 * The host's list of injection sources. Plugins obtain this bean through the plugin SDK, register their provider while
 * they run, and unregister it when they stop; an unregistered provider stops affecting traffic immediately.
 *
 * <p>Providers run on the request path: {@link PromptInjectionProvider#sections} must be cheap, must not block, and must
 * be safe to call concurrently. A provider that throws is skipped for that request, not retried.
 */
public interface PromptInjectionRegistry {

    /**
     * Registers a provider on behalf of {@code owner} (a plugin id). The host revokes an owner when that plugin is torn
     * down, so a provider cannot keep injecting after its plugin is gone — even when its {@code stop()} callback failed.
     */
    void register(String owner, PromptInjectionProvider provider);

    /** Convenience for callers that do not need host-side revocation by owner. */
    default void register(PromptInjectionProvider provider) {
        register("", provider);
    }

    void unregister(PromptInjectionProvider provider);

    /** Drops every provider registered under {@code owner}. */
    void revoke(String owner);

    /** Snapshot of the registered providers, in registration order. */
    List<PromptInjectionProvider> providers();
}
