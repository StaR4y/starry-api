package tech.starryapi.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.proxy.PromptInjectionProvider;
import tech.starryapi.proxy.PromptInjectionRegistry;

/**
 * The host's list of injection sources as one plugin gets it: what the plugin registers is filed under its own id whatever it
 * passes (nothing, or its id in any case; another name is refused), so that the host finds it by that id when the plugin is torn
 * down. It lists, unregisters and revokes what the plugin itself registered and nobody else's: a provider sees every prompt that
 * passes, and is not for another plugin to call or to take away.
 *
 * <p>A plugin whose context has been revoked can not register any more, not even one that is about to; unregistering stays possible,
 * as a stop callback does it.
 */
final class PromptInjectionRegistryView implements PromptInjectionRegistry {

    private final PromptInjectionRegistry registry;
    private final String pluginId;
    private final BooleanSupplier active;
    private final PluginApiObserver observer;
    /** What this plugin has registered, by identity: a provider's own equals is the plugin's code. */
    private final List<PromptInjectionProvider> own = new ArrayList<>();

    PromptInjectionRegistryView(PromptInjectionRegistry registry, String pluginId, BooleanSupplier active, PluginApiObserver observer) {
        this.registry = registry;
        this.pluginId = pluginId;
        this.active = active;
        this.observer = observer;
    }

    @Override
    public synchronized void register(String owner, PromptInjectionProvider provider) {
        if (provider == null) return;
        var call = observer.call(Action.REGISTER_INJECTION, "PromptInjectionRegistry.register", provider.getClass().getName(), Map.of(), true);
        observer.run(call, () -> {
            if (!active.getAsBoolean()) throw PluginRefusal.revoked();
            requireOwn(owner, "register an injection source");
            registry.register(pluginId, provider);
            if (!active.getAsBoolean()) {
                // The host has taken away what the plugin had registered, perhaps just before this one got there.
                registry.unregister(provider);
                own.clear();
                throw PluginRefusal.revoked();
            }
            if (own.stream().noneMatch(known -> known == provider)) own.add(provider);
            return null;
        });
    }

    @Override
    public synchronized void unregister(PromptInjectionProvider provider) {
        if (provider == null || !own.removeIf(known -> known == provider)) return;
        var call = observer.call(Action.UNREGISTER_INJECTION, "PromptInjectionRegistry.unregister", provider.getClass().getName(), Map.of(), true);
        observer.run(call, () -> {
            registry.unregister(provider);
            return null;
        });
    }

    @Override
    public synchronized void revoke(String owner) {
        var call = observer.call(Action.UNREGISTER_INJECTION, "PromptInjectionRegistry.revoke", "", Map.of(), true);
        observer.run(call, () -> {
            requireOwn(owner, "revoke an injection source");
            registry.revoke(pluginId);
            own.clear();
            return null;
        });
    }

    @Override
    public synchronized List<PromptInjectionProvider> providers() {
        return List.copyOf(own);
    }

    synchronized boolean isEmpty() { return own.isEmpty(); }

    private void requireOwn(String owner, String action) {
        if (owner != null && !owner.isBlank() && !pluginId.equalsIgnoreCase(owner.trim())) {
            throw new IllegalArgumentException("A plugin can " + action + " only under its own id");
        }
    }
}
