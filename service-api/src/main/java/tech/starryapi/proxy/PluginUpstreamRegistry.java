package tech.starryapi.proxy;

/**
 * The host's table of plugin-served upstreams. A plugin obtains this bean through the plugin SDK
 * ({@code context().service(PluginUpstreamRegistry.class)}), registers its upstream while it runs, and unregisters it when
 * it stops. The host revokes an owner when its plugin is torn down, so an upstream cannot outlive its plugin, even when its
 * {@code stop()} callback failed.
 *
 * <p>What the plugin gets is a view of the table that is its own: whatever {@code owner} it passes to {@link #register} is its
 * own plugin id (any other is refused), and what it unregisters or revokes is what it registered. A plugin cannot register under
 * another plugin's name, replace another plugin's registration, or keep an upstream that the host revokes.
 */
public interface PluginUpstreamRegistry {

    /**
     * Registers {@code upstream} as the answer to {@code plugin://<owner>/...} Base URLs, and as the upstream of the models
     * the catalog lists under the provider {@code vendor}. Registering again under the same {@code owner} replaces what it
     * registered before. Only accounts of the provider {@code vendor} whose Base URL names {@code owner} are served by this
     * upstream: an account of the vendor that names another plugin is served by neither. The calls of what is replaced, revoked
     * or unregistered are cancelled, and fail.
     *
     * <p>The models of the vendor are those the catalog lists under it, switched off ones included, and those it listed before
     * in this process (a model that was deleted is still the plugin's: nobody else may answer its prompt). A model that the
     * catalog never listed, that has not been synced to it yet or that is mistyped, is the plugin's too when its id starts with
     * {@code modelPrefix}; without one it is not, and a request for it takes the route of a model nobody knows. The host
     * remembers the prefix with the vendor until it restarts, so it holds after the plugin has stopped or been removed, and a
     * request for such a model then fails as the plugin's models do while it is not running. A model that another provider lists
     * (a built-in one among them) is never claimed by a prefix, however alike the ids are.
     *
     * @param owner the id of the registering plugin, which is also the host part of its accounts' Base URLs
     * @param vendor the provider name of its models in the model catalog ("WorkBuddy"); at most 64 characters
     * @param modelPrefix the leading part of the ids of its models ("workbuddy-"; compared in lower case), 1 to 64 characters
     *     of {@code A-Z a-z 0-9 . _ ~ : / -}; null or blank for none
     * @throws IllegalArgumentException when {@code owner} or {@code vendor} is blank, {@code vendor} is longer than 64
     *     characters or is the name of a built-in provider (OpenAI, Anthropic, Google, DeepSeek, Kiro, ...), {@code modelPrefix}
     *     is not a prefix as described, or {@code upstream} is null
     * @throws IllegalStateException when another plugin has registered {@code vendor} or claimed {@code modelPrefix}, or the
     *     plugin has claimed too many prefixes
     */
    void register(String owner, String vendor, String modelPrefix, PluginUpstream upstream);

    /** {@link #register(String, String, String, PluginUpstream)} without a model prefix: the models of the vendor are those the catalog lists. */
    default void register(String owner, String vendor, PluginUpstream upstream) {
        register(owner, vendor, null, upstream);
    }

    /** Drops {@code upstream} wherever it is registered; unknown or null does nothing. */
    void unregister(PluginUpstream upstream);

    /** Drops what {@code owner} registered. The host calls it when the plugin is torn down. */
    void revoke(String owner);
}
