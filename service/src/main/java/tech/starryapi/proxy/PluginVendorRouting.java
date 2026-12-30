package tech.starryapi.proxy;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.plugin.PluginUpstreamHub;

/**
 * Tells the facade which models belong to a plugin. A plugin registers an upstream for a vendor (a provider of the model
 * catalog) and lists its models under that provider; a request for one of those models goes to the accounts that plugin
 * serves and to no other account, whichever endpoint it came in by.
 *
 * <p>A vendor is a plugin's as long as the host has any sign of it, and not only while the plugin runs: the models stay in the
 * catalog when the plugin stops, and a request for one must then fail, not be taken by whatever other account the generic
 * routes would find for a model of a custom vendor (its prompt would go to a third party's relay). The signs are a plugin that
 * serves the vendor now, a plugin that has registered it since the host started, and an account of the pool, enabled or
 * switched off (disabled, suspended), whose Base URL is a plugin URL and whose provider it is (which covers a host restarted
 * while the plugin is stopped). An account counts only if the plugin it names may serve the provider: a plugin that has run in
 * this process serves the vendors it registered and no other, so an account of another provider that points at it (an edit, a
 * mistake) does not make that provider a plugin's; a plugin that has not run yet can not be checked, and the account's word
 * stands. A vendor that is claimed and not served has no account that can serve it: the pool is empty and so is the retest
 * filter.
 *
 * <p>The question is asked for every request, so it costs two volatile reads where no plugin has ever registered and no
 * account points at one, which is how a deployment without plugins behaves: nothing is looked up, and every route, pool and
 * filter is the one it always was.
 *
 * <p>The model is the catalog's by its id (any case, with or without the {@code starry/} prefix). The catalog lists a model
 * that an administrator switched off as well as the enabled ones, and a switched-off model is still its provider's: the prompt
 * for it must not take the route of a model nobody knows (it would go to a built-in account, a third party's relay). An id the
 * catalog does not list is read the way the facade's own catalog lookup reads it, which would otherwise send the request to the
 * generic pool as the model of a custom vendor: by what follows the last {@code /}, without {@code -} and {@code _}. The first
 * model of the catalog with that identity decides, whatever its provider, as it does in the facade: a request that is a
 * built-in's or another vendor's by that identity is never claimed, and an id the catalog lists always wins over a look-alike.
 * A model that is none of these is read once more without the suffixes the rest of the host reads through, a trailing
 * {@code @tier} selector and then {@code -fast}: they make no model foreign (the plugin, or the refusal of a pool with no account
 * of it, answers a model name it does not know).
 *
 * <p>An id that the catalog does not list any more (a model that was deleted) is read as the provider it was last listed under in
 * this process, by the same identities, as long as the catalog lists nothing for it; ids of built-in providers are not kept. And an
 * id that no provider lists and that this process never saw listed (a model not synced yet, a typo) is the plugin's when it starts
 * with a prefix the plugin declared when it registered ({@link PluginUpstreamHub#vendorByModelPrefix}): the last thing looked at, so a
 * prefix never takes an id from the provider that lists it, a built-in one among them. Without a prefix such an id is nobody's.
 */
@Component
public class PluginVendorRouting {

    private static final Logger LOG = LoggerFactory.getLogger(PluginVendorRouting.class);
    /** How many ids (and as many compact ids) are kept of the models that were listed: the catalog of an administrator is not endless. */
    static final int MAX_REMEMBERED_IDS = 20_000;

    private final ModelCatalogProvider catalog;
    private final PluginUpstreamHub upstreams;
    private volatile Index index = new Index(null, null, Map.of(), Map.of());
    /** Where the pool says which providers its plugin-bound accounts have; a routing built without one knows only the registrations. */
    private volatile AccountPoolService accounts;
    /**
     * The provider each id was last listed under since this process started, by id and by compact id, for every provider that is
     * not a built-in one (whether a plugin serves it is read when the id is asked about, not when it is listed: a plugin may register
     * after the catalog was synced). Nothing takes an id out: a model that is deleted from the catalog is still its provider's.
     */
    private final Map<String, String> everListedById = new ConcurrentHashMap<>();
    private final Map<String, String> everListedByCompactId = new ConcurrentHashMap<>();
    private final AtomicBoolean everListedFull = new AtomicBoolean();

    /**
     * The catalog as of one snapshot of its model lists (the enabled models and the managed ones, which add those switched off):
     * the provider of each model, by id and by compact id, the first listing winning in both, the enabled models before the
     * switched-off ones.
     */
    private record Index(List<ModelDtos.ModelSpec> source, List<ModelDtos.ManagedModelResponse> managedSource,
                         Map<String, String> providerById, Map<String, String> providerByCompactId) {
    }

    public PluginVendorRouting(ModelCatalogProvider catalog, PluginUpstreamHub upstreams) {
        this.catalog = catalog;
        this.upstreams = upstreams;
    }

    @Autowired(required = false)
    void useAccountPool(AccountPoolService accounts) {
        this.accounts = accounts;
    }

    /**
     * The vendor that owns {@code model}: the provider the catalog lists it under (switched off or not, or as it was last
     * listed when it is not listed any more; as the plugin registered it while the plugin runs), when a plugin owns that provider;
     * for a model that no provider ever listed, the vendor of the plugin that declared a prefix the id starts with. Empty for any
     * other model, and for every model while no plugin has registered and no account points at one.
     */
    public Optional<String> vendorOf(String model) {
        AccountPoolService pool = accounts;
        Set<String> bound = pool == null ? Set.of() : pool.pluginBoundProviders();
        if (!upstreams.hasEverRegistered() && bound.isEmpty()) {
            return Optional.empty();
        }
        String id = routeId(model);
        if (id.isEmpty()) {
            return Optional.empty();
        }
        Index snapshot = index();
        // The exact id; or, when the catalog lists none, the model it would be taken for (it costs the one string made of the id).
        String provider = providerOf(snapshot, id);
        if (provider == null) {
            provider = providerOfBareSpelling(snapshot, id);
        }
        if (provider != null) {
            return pluginVendor(provider, pool, bound);
        }
        // Nobody lists the model, now or before: it is a plugin's only if the plugin said so by the start of the ids of its models.
        Optional<String> declared = upstreams.vendorByModelPrefix(id);
        return declared.isPresent() ? pluginVendor(declared.get(), pool, bound) : Optional.empty();
    }

    /**
     * Whether the catalog provider {@code provider} is a plugin's by any sign {@link #vendorOf} reads (never a built-in one):
     * what decides that no tier configuration is kept for it.
     */
    public boolean isPluginProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return false;
        }
        AccountPoolService pool = accounts;
        Set<String> bound = pool == null ? Set.of() : pool.pluginBoundProviders();
        if (!upstreams.hasEverRegistered() && bound.isEmpty()) {
            return false;
        }
        return pluginVendor(provider, pool, bound).isPresent();
    }

    /**
     * The provider of the model that {@code id} is a spelling of once a trailing {@code @tier} selector and then {@code -fast} are
     * taken off, the way the tier selector and the priority mode read a name; null if there is no such model or nothing to take
     * off. {@code workbuddy-glm-5.2-fast} and {@code workbuddy-glm-5.2@l2} are requests for the plugin's model, whatever the tiers and
     * the priority mode make of the name; a built-in model's are not (its provider is never claimed). Nothing is made of a
     * name that has neither suffix.
     */
    private String providerOfBareSpelling(Index snapshot, String id) {
        String bare = id;
        int at = bare.lastIndexOf('@');
        if (at > 0) {
            bare = bare.substring(0, at);
            // What is left of the name is looked up as it is first: an id the catalog lists with -fast at its end is that model.
            String provider = providerOf(snapshot, bare);
            if (provider != null) {
                return provider;
            }
        }
        if (bare.endsWith("-fast") && bare.length() > "-fast".length()) {
            return providerOf(snapshot, bare.substring(0, bare.length() - "-fast".length()));
        }
        return null;
    }

    /**
     * The provider of the model the catalog lists as {@code id}, or else of the first model it lists with the same compact id; failing
     * that, the provider a model with that id or compact id was last listed under before; null if none. What the catalog lists
     * now, the same way the facade reads it, comes first.
     */
    private String providerOf(Index snapshot, String id) {
        String provider = snapshot.providerById().get(id);
        if (provider != null) {
            return provider;
        }
        String compact = compactId(id);
        provider = snapshot.providerByCompactId().get(compact);
        if (provider != null) {
            return provider;
        }
        provider = everListedById.get(id);
        return provider != null ? provider : everListedByCompactId.get(compact);
    }

    /** The vendor, if {@code provider} is a plugin's: served now, registered before, or the provider of a plugin-bound account. */
    private Optional<String> pluginVendor(String provider, AccountPoolService pool, Set<String> bound) {
        // A built-in provider is nobody's but the host's, whatever an account says: it can never be claimed.
        if (AccountPlatforms.isFirstClassAccountProvider(provider)) {
            return Optional.empty();
        }
        Optional<PluginUpstreamHub.Entry> serving = upstreams.byVendor(provider);
        if (serving.isPresent()) {
            return Optional.of(serving.get().vendor());
        }
        if (upstreams.hasEverRegistered(provider)) {
            return Optional.of(provider.trim());
        }
        String key = AccountPlatforms.key(provider);
        if (bound.contains(key) && pointsAtAPluginThatMayServe(pool, key)) {
            return Optional.of(provider.trim());
        }
        return Optional.empty();
    }

    /**
     * Whether an account of the provider {@code key} that points at a plugin makes the provider that plugin's. A plugin that has
     * run in this process serves the vendors it registered, and a vendor it registered is claimed by that registration; so an
     * account that names such a plugin and still has another provider (an administrator's edit, a mistake) says nothing about its
     * provider, and the provider's own relays are not cut off by it. A plugin that has not run here yet (the host restarted with
     * it stopped) can not be checked, and the account's word stands: the vendor is claimed, which fails closed. A pool that does
     * not say which plugins its accounts name leaves the claim as the provider's.
     */
    private boolean pointsAtAPluginThatMayServe(AccountPoolService pool, String key) {
        Set<String> owners = pool == null ? Set.of() : pool.pluginOwnersOf(key);
        if (owners.isEmpty()) {
            return true;
        }
        for (String owner : owners) {
            if (!upstreams.hasEverRegisteredOwner(owner)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The accounts of {@code vendor} the plugin serves {@code model} with, enabled or not: what the facade retests when none is
     * available. None while the plugin does not run: it can not be asked, and no other account is the vendor's.
     */
    public Predicate<ProxyAccountEntity> accountFilter(String vendor, String model) {
        return upstreams.servingAccounts(vendor, model);
    }

    private Index index() {
        List<ModelDtos.ModelSpec> models = catalog.models();
        List<ModelDtos.ManagedModelResponse> managed = catalog.managedModels();
        Index current = index;
        if (current.source() == models && current.managedSource() == managed) {
            return current;
        }
        Map<String, String> byId = new HashMap<>();
        Map<String, String> byCompactId = new HashMap<>();
        if (models != null) {
            for (ModelDtos.ModelSpec spec : models) {
                if (spec != null) {
                    list(byId, byCompactId, spec.id(), spec.provider());
                }
            }
        }
        if (managed != null) {
            // The ones switched off come after the enabled ones: the facade reads the enabled ones only, and what it finds wins.
            for (ModelDtos.ManagedModelResponse model : managed) {
                if (model != null) {
                    list(byId, byCompactId, model.id(), model.provider());
                }
            }
        }
        remember(byId, byCompactId);
        Index built = new Index(models, managed, Map.copyOf(byId), Map.copyOf(byCompactId));
        index = built;
        return built;
    }

    private static void list(Map<String, String> byId, Map<String, String> byCompactId, String modelId, String provider) {
        if (modelId == null || provider == null) {
            return;
        }
        String id = routeId(modelId);
        byId.putIfAbsent(id, provider);
        String compact = compactId(id);
        if (!compact.isEmpty()) {
            byCompactId.putIfAbsent(compact, provider);
        }
    }

    /** Keeps what this snapshot lists under providers that are not built-in ones, for as long as the process lives (up to a limit). */
    private void remember(Map<String, String> byId, Map<String, String> byCompactId) {
        byId.forEach((id, provider) -> rememberOne(everListedById, id, provider));
        byCompactId.forEach((compact, provider) -> rememberOne(everListedByCompactId, compact, provider));
    }

    private void rememberOne(Map<String, String> kept, String key, String provider) {
        if (AccountPlatforms.isFirstClassAccountProvider(provider)) {
            return;
        }
        if (kept.size() >= MAX_REMEMBERED_IDS && !kept.containsKey(key)) {
            if (everListedFull.compareAndSet(false, true)) {
                LOG.warn("The catalog lists more than {} model ids under providers of its own: the ones listed from now on are not"
                    + " remembered once they are deleted", MAX_REMEMBERED_IDS);
            }
            return;
        }
        kept.put(key, provider);
    }

    /** The id as routing reads it: trimmed, lower case, without the gateway's own {@code starry/} prefix. */
    private static String routeId(String model) {
        String normalized = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith("starry/") ? normalized.substring("starry/".length()) : normalized;
    }

    /** What the facade's catalog lookup compares ids by: the part after the last {@code /}, without {@code -} and {@code _}. */
    private static String compactId(String id) {
        int start = id.lastIndexOf('/') + 1;
        if (start == 0 && id.indexOf('-') < 0 && id.indexOf('_') < 0) {
            // Nothing to take out: the id is its own compact form, and nothing is allocated.
            return id;
        }
        StringBuilder compact = new StringBuilder(id.length() - start);
        for (int position = start; position < id.length(); position++) {
            char next = id.charAt(position);
            if (next != '-' && next != '_') {
                compact.append(next);
            }
        }
        return compact.toString();
    }
}
