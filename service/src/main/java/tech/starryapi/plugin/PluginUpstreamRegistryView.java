package tech.starryapi.plugin;

import java.util.Map;
import java.util.function.BooleanSupplier;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRegistry;

/**
 * The host's table of upstreams as one plugin gets it: bound to the id of that plugin. The runtime revokes and waits for the
 * calls of a plugin by its id, so what a plugin registers has to be filed under its id and nobody else's: through this view the
 * owner of a registration is the plugin's own id (the plugin may spell it in any case, and any other name is refused), and what
 * the plugin unregisters or revokes is what it registered. A plugin can not register as another plugin, replace another plugin's
 * registration, take it away, or keep an upstream that the host revokes.
 *
 * <p>A plugin whose context has been revoked can not register any more, not even one that is about to; taking its upstream away
 * stays possible, as it is what a stop callback does. A plugin has one upstream (registering again replaces it), and this is the one it can unregister.
 */
final class PluginUpstreamRegistryView implements PluginUpstreamRegistry {

    private final PluginUpstreamRegistry registry;
    private final String pluginId;
    private final BooleanSupplier active;
    private final PluginApiObserver observer;
    /** What this plugin registered last, and has not unregistered or revoked since. */
    private PluginUpstream current;

    PluginUpstreamRegistryView(PluginUpstreamRegistry registry, String pluginId, BooleanSupplier active, PluginApiObserver observer) {
        this.registry = registry;
        this.pluginId = pluginId;
        this.active = active;
        this.observer = observer;
    }

    @Override
    public synchronized void register(String owner, String vendor, String modelPrefix, PluginUpstream upstream) {
        var call = observer.call(Action.REGISTER_UPSTREAM, "PluginUpstreamRegistry.register", vendor == null ? "" : vendor,
            modelPrefix == null || modelPrefix.isBlank() ? Map.of() : Map.of("model_prefix", modelPrefix), true);
        try {
            if (!active.getAsBoolean()) {
                throw PluginRefusal.revoked();
            }
            requireOwn(owner, "register an upstream");
            registry.register(pluginId, vendor, modelPrefix, upstream);
            if (!active.getAsBoolean()) {
                // The host has taken away what the plugin had registered, perhaps just before this one got there.
                registry.unregister(upstream);
                current = null;
                throw PluginRefusal.revoked();
            }
            current = upstream;
            call.succeeded(null);
        } catch (PluginRefusal refusal) {
            call.failed(refusal);
            throw refusal;
        } catch (IllegalStateException taken) {
            // Another plugin has the vendor or the prefix.
            call.refused("CONFLICT", taken);
            throw taken;
        } catch (RuntimeException failure) {
            call.failed(failure);
            throw failure;
        }
    }

    @Override
    public synchronized void unregister(PluginUpstream upstream) {
        // Only the upstream this plugin registered: another plugin's can not be named here, and one that was replaced is gone.
        if (upstream != null && upstream == current) {
            var call = observer.call(Action.UNREGISTER_UPSTREAM, "PluginUpstreamRegistry.unregister", "", Map.of(), true);
            observer.run(call, () -> {
                registry.unregister(upstream);
                current = null;
                return null;
            });
        }
    }

    @Override
    public synchronized void revoke(String owner) {
        if (owner == null || owner.isBlank()) {
            return;
        }
        var call = observer.call(Action.UNREGISTER_UPSTREAM, "PluginUpstreamRegistry.revoke", "", Map.of(), true);
        observer.run(call, () -> {
            requireOwn(owner, "revoke an upstream");
            registry.revoke(pluginId);
            current = null;
            return null;
        });
    }

    synchronized boolean isEmpty() {
        return current == null;
    }

    private void requireOwn(String owner, String action) {
        if (owner == null || !pluginId.equalsIgnoreCase(owner.trim())) {
            throw new IllegalArgumentException("A plugin can " + action + " only under its own id");
        }
    }
}
