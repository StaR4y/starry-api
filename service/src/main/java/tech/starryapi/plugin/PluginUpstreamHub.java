package tech.starryapi.plugin;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRegistry;

/**
 * The plugin-served upstreams, by plugin (the host part of {@code plugin://<owner>/...}) and by vendor (the provider the
 * plugin's models are listed under). Registration and revocation happen on plugin lifecycle threads while reads happen on
 * the request path, so the two lookups are immutable maps behind a volatile reference: a read never waits, and a write copies
 * them (there are few plugins).
 *
 * <p>A plugin may also declare, when it registers, the prefix of the ids of its vendor's models. The prefixes are remembered
 * for as long as the process lives, like the vendors are: {@link #vendorByModelPrefix} tells whose an id is that no provider of the
 * catalog lists.
 */
@Component
public class PluginUpstreamHub implements PluginUpstreamRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(PluginUpstreamHub.class);
    static final int MAX_VENDOR_LENGTH = 64;
    static final int MAX_OWNER_LENGTH = 80;
    /** What a model prefix is made of, after it was put in lower case. */
    private static final Pattern MODEL_PREFIX = Pattern.compile("[a-z0-9._~:/-]{1,64}");
    /** How many different prefixes one plugin may have claimed in this process: they are remembered for as long as it lives. */
    static final int MAX_PREFIXES_PER_OWNER = 16;
    /** What can stand in the host part of a URL as it is: the characters of a plugin id, and the rest of the unreserved ones. */
    private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9._~-]+");

    /**
     * What one plugin registered: {@code owner} and {@code vendor} as it wrote them, and how long the registration lasts. A
     * call that began under it ends with it.
     */
    public record Entry(String owner, String vendor, PluginUpstream upstream, Lifetime lifetime) {
    }

    /** How long one registration lasts: it is over when it is revoked, unregistered or replaced, and it never starts again. */
    public static final class Lifetime {
        private final Sinks.Empty<Void> over = Sinks.empty();
        private volatile boolean ended;

        private void end() {
            ended = true;
            over.tryEmitEmpty();
        }

        public boolean isOver() {
            return ended;
        }

        /**
         * Completes when the registration is over (at once for one that is). The signal is handed to another thread, so what
         * a plugin does when its call is cancelled does not run on the thread that revokes it.
         */
        public Mono<Void> whenOver() {
            return over.asMono().publishOn(Schedulers.boundedElastic());
        }
    }

    /** A call into the code of a plugin that has not ended. The plugin's classes are not unloaded while one is open. */
    public static final class Call {
        private final Calls calls;
        private final AtomicBoolean open = new AtomicBoolean(true);

        private Call(Calls calls) {
            this.calls = calls;
        }

        /** Marks the end of the call. Only the first call of this method counts, whatever the outcome of the call was. */
        public void end() {
            if (open.compareAndSet(true, false)) {
                calls.ended();
            }
        }
    }

    /** The calls of one plugin that are open. */
    private static final class Calls {
        private int open;

        synchronized void began() {
            open++;
        }

        synchronized void ended() {
            if (--open == 0) {
                notifyAll();
            }
        }

        synchronized int open() {
            return open;
        }

        synchronized boolean awaitNone(long nanos) throws InterruptedException {
            long end = System.nanoTime() + nanos;
            while (open > 0) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return true;
        }
    }

    private record Table(Map<String, Entry> byOwner, Map<String, Entry> byVendor) {
        static final Table EMPTY = new Table(Map.of(), Map.of());
    }

    /** The leading part of the model ids a plugin declared for its vendor ({@code prefix}, lower case), and who declared it. */
    private record PrefixClaim(String prefix, String vendor, String owner) {
    }

    private final Object writes = new Object();
    private volatile Table table = Table.EMPTY;
    /**
     * The vendors (by {@link AccountPlatforms#key}) a plugin has registered since this process started. Nothing takes a vendor
     * out of it: a plugin that stops, reloads or is removed leaves its models in the catalog, and nobody else may serve them.
     */
    private volatile Set<String> everRegistered = Set.of();
    /**
     * The plugins (by owner, as {@link AccountPlatforms#pluginOwner} spells it) that have registered an upstream since this process
     * started, whichever vendor they served. Like {@link #everRegistered} it is only ever added to.
     */
    private volatile Set<String> everRegisteredOwners = Set.of();
    /**
     * The model prefixes (see {@link PluginUpstreamRegistry#register(String, String, String, PluginUpstream)}) plugins have
     * declared since this process started, the longest first, with the vendor each stands for. Nothing takes one out of it, as
     * nothing takes a vendor out of {@link #everRegistered}: the ids a plugin's models may have outlive the plugin.
     */
    private volatile List<PrefixClaim> prefixClaims = List.of();
    /** The calls into the code of each plugin that are open, by owner. A plugin is listed from its first call on. */
    private final ConcurrentMap<String, Calls> calls = new ConcurrentHashMap<>();

    @Override
    public void register(String owner, String vendor, String modelPrefix, PluginUpstream upstream) {
        String ownerName = owner == null ? "" : owner.trim();
        if (ownerName.isEmpty() || ownerName.length() > MAX_OWNER_LENGTH || !OWNER.matcher(ownerName).matches()) {
            throw new IllegalArgumentException("The owner of an upstream must be the id of the registering plugin");
        }
        String vendorName = vendor == null ? "" : vendor.trim();
        if (vendorName.isEmpty()) {
            throw new IllegalArgumentException("The vendor of an upstream must not be blank");
        }
        if (vendorName.length() > MAX_VENDOR_LENGTH) {
            throw new IllegalArgumentException("The vendor of an upstream must not be longer than " + MAX_VENDOR_LENGTH + " characters");
        }
        if (AccountPlatforms.isFirstClassAccountProvider(vendorName)) {
            throw new IllegalArgumentException("A plugin can not serve the built-in provider " + vendorName);
        }
        if (upstream == null) {
            throw new IllegalArgumentException("upstream must not be null");
        }
        String prefix = modelPrefix == null ? "" : modelPrefix.trim().toLowerCase(Locale.ROOT);
        if (!prefix.isEmpty() && !MODEL_PREFIX.matcher(prefix).matches()) {
            throw new IllegalArgumentException("The model prefix of an upstream must be 1 to 64 characters of A-Z a-z 0-9 . _ ~ : / -");
        }
        String ownerKey = ownerKey(ownerName);
        String vendorKey = AccountPlatforms.key(vendorName);
        Entry entry = new Entry(ownerName, vendorName, upstream, new Lifetime());
        Entry replaced;
        synchronized (writes) {
            Table current = table;
            Entry holder = current.byVendor().get(vendorKey);
            if (holder != null && !ownerKey(holder.owner()).equals(ownerKey)) {
                throw new IllegalStateException("The vendor " + vendorName + " is already served by another plugin");
            }
            if (!prefix.isEmpty()) {
                requireClaimable(prefix, ownerKey);
            }
            Map<String, Entry> byOwner = new HashMap<>(current.byOwner());
            Map<String, Entry> byVendor = new HashMap<>(current.byVendor());
            // A plugin has one upstream: registering again, under the same vendor or another, replaces it.
            replaced = byOwner.put(ownerKey, entry);
            if (replaced != null) {
                byVendor.remove(AccountPlatforms.key(replaced.vendor()));
            }
            byVendor.put(vendorKey, entry);
            table = new Table(Map.copyOf(byOwner), Map.copyOf(byVendor));
            if (!everRegistered.contains(vendorKey)) {
                Set<String> grown = new HashSet<>(everRegistered);
                grown.add(vendorKey);
                everRegistered = Set.copyOf(grown);
            }
            if (!everRegisteredOwners.contains(ownerKey)) {
                Set<String> grown = new HashSet<>(everRegisteredOwners);
                grown.add(ownerKey);
                everRegisteredOwners = Set.copyOf(grown);
            }
            if (!prefix.isEmpty()) {
                claim(prefix, vendorName, ownerKey);
            }
        }
        if (replaced != null) {
            // What the replaced registration was serving ends with it: its calls are cancelled, and fail.
            replaced.lifetime().end();
        }
        LOG.info("plugin upstream {}: owner={} vendor={} prefix={} type={}", replaced == null ? "registered" : "replaced",
            ownerName, vendorName, prefix, upstream.getClass().getName());
    }

    /** Refuses a prefix that another plugin has claimed, or one more than a plugin may claim. Runs under the lock of the writes. */
    private void requireClaimable(String prefix, String ownerKey) {
        int others = 0;
        for (PrefixClaim claim : prefixClaims) {
            if (claim.prefix().equals(prefix)) {
                if (!claim.owner().equals(ownerKey)) {
                    throw new IllegalStateException("The model prefix " + prefix + " is already claimed by another plugin");
                }
            } else if (claim.owner().equals(ownerKey)) {
                others++;
            }
        }
        if (others >= MAX_PREFIXES_PER_OWNER) {
            throw new IllegalStateException("A plugin can not claim more than " + MAX_PREFIXES_PER_OWNER + " model prefixes");
        }
    }

    /** Remembers {@code prefix} for {@code vendor}, replacing what the same plugin declared for it before. Runs under the lock of the writes. */
    private void claim(String prefix, String vendor, String ownerKey) {
        List<PrefixClaim> next = new ArrayList<>(prefixClaims);
        next.removeIf(claim -> claim.prefix().equals(prefix));
        next.add(new PrefixClaim(prefix, vendor, ownerKey));
        next.sort(Comparator.comparingInt((PrefixClaim claim) -> claim.prefix().length()).reversed());
        prefixClaims = List.copyOf(next);
    }

    /**
     * The vendor whose plugin declared a prefix that {@code modelId} starts with, the longest prefix deciding, or empty: the
     * vendor of a model that no provider lists (a model not synced to the catalog yet, one that was deleted or mistyped). The id is
     * compared in lower case, and by what follows its last {@code /} as well. A prefix outlives the registration it came with, as
     * the vendor does. Reading it costs a look at a list that is empty until a plugin declares a prefix.
     */
    public Optional<String> vendorByModelPrefix(String modelId) {
        List<PrefixClaim> claims = prefixClaims;
        if (claims.isEmpty() || modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        String id = modelId.trim().toLowerCase(Locale.ROOT);
        int local = id.lastIndexOf('/') + 1;
        for (PrefixClaim claim : claims) {
            if (id.startsWith(claim.prefix()) || (local > 0 && id.startsWith(claim.prefix(), local))) {
                return Optional.of(claim.vendor());
            }
        }
        return Optional.empty();
    }

    @Override
    public void unregister(PluginUpstream upstream) {
        if (upstream == null) {
            return;
        }
        int removed = removeWhere(entry -> entry.upstream() == upstream);
        if (removed > 0) {
            LOG.info("plugin upstream unregistered: type={}", upstream.getClass().getName());
        }
    }

    @Override
    public void revoke(String owner) {
        revoke(owner, false);
    }

    /**
     * Drops what {@code owner} registered. {@code afterStop} says that this runs after the plugin's stop callback (or in place of
     * it, when it failed or never returned): the revocation that comes before it is the normal one and only worth a note, while one
     * that finds something still registered then is a plugin that registered during its stop, or one that was stuck, and a warning.
     */
    public void revoke(String owner, boolean afterStop) {
        if (owner == null || owner.isBlank()) {
            return;
        }
        String key = ownerKey(owner);
        int removed = removeWhere(entry -> ownerKey(entry.owner()).equals(key));
        if (removed > 0) {
            if (afterStop) {
                LOG.warn("plugin upstream was still registered after its plugin was stopped, revoked now: owner={}", key);
            } else {
                LOG.info("plugin upstream revoked for owner={}", key);
            }
        }
    }

    /** Takes the matching registrations out and ends them: their open calls are cancelled. Returns how many there were. */
    private int removeWhere(Predicate<Entry> match) {
        List<Entry> removed = new ArrayList<>();
        synchronized (writes) {
            Table current = table;
            Map<String, Entry> byOwner = new HashMap<>(current.byOwner());
            Map<String, Entry> byVendor = new HashMap<>(current.byVendor());
            for (Entry entry : current.byOwner().values()) {
                if (match.test(entry)) {
                    byOwner.remove(ownerKey(entry.owner()));
                    byVendor.remove(AccountPlatforms.key(entry.vendor()));
                    removed.add(entry);
                }
            }
            if (!removed.isEmpty()) {
                table = new Table(Map.copyOf(byOwner), Map.copyOf(byVendor));
            }
        }
        // Outside the lock: ending a registration hands its signal to another thread, but it is no reason to hold up a write.
        removed.forEach(entry -> entry.lifetime().end());
        return removed.size();
    }

    /**
     * Marks the start of a call into the code of the plugin {@code owner}; {@link Call#end} marks its end. The runtime waits for
     * the calls of a plugin to end ({@link #awaitNoCalls}) before it unloads the plugin's classes.
     */
    public Call startCall(String owner) {
        Calls open = calls.computeIfAbsent(ownerKey(owner), key -> new Calls());
        open.began();
        return new Call(open);
    }

    /** How many calls into the code of the plugin {@code owner} are open. */
    public int callsInFlight(String owner) {
        Calls open = calls.get(ownerKey(owner));
        return open == null ? 0 : open.open();
    }

    /** Waits until no call into the code of the plugin {@code owner} is open, for at most {@code timeout}; false if one still is. */
    public boolean awaitNoCalls(String owner, Duration timeout) throws InterruptedException {
        Calls open = calls.get(ownerKey(owner));
        return open == null || open.awaitNone(Math.max(0, timeout.toNanos()));
    }

    /** Whether no plugin serves an upstream right now (see {@link #hasEverRegistered()} for whether one ever did). */
    public boolean isEmpty() {
        return table.byOwner().isEmpty();
    }

    /** The upstream registered by the plugin {@code owner}, matched like the host part of a URL, without regard to case. */
    public Optional<Entry> byOwner(String owner) {
        if (owner == null || owner.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(table.byOwner().get(ownerKey(owner)));
    }

    /** Whether the catalog provider {@code provider} is served by a plugin that is running. */
    public boolean isVendor(String provider) {
        return byVendor(provider).isPresent();
    }

    /**
     * Whether any plugin has registered an upstream since this process started, running now or not. While none has, there is no
     * vendor that can be a plugin's and routing looks no further: one volatile read.
     */
    public boolean hasEverRegistered() {
        return !everRegistered.isEmpty();
    }

    /**
     * Whether a plugin has registered the catalog provider {@code provider} since this process started, running now or not
     * (case and blanks do not count). A plugin that stopped is no less the vendor of its models: they must not be served by
     * any other account.
     */
    public boolean hasEverRegistered(String provider) {
        return provider != null && everRegistered.contains(AccountPlatforms.key(provider));
    }

    /**
     * Whether the plugin {@code owner} has registered an upstream since this process started, whichever vendor it served and
     * whether it runs now (case and blanks do not count). A plugin that has run here serves the vendors it registered and no other,
     * which is what an account that points at it for another provider is checked against; one that has not run can not be.
     */
    public boolean hasEverRegisteredOwner(String owner) {
        return owner != null && !owner.isBlank() && everRegisteredOwners.contains(ownerKey(owner));
    }

    /** The upstream of the plugin that serves the catalog provider {@code provider} (case and blanks do not count). */
    public Optional<Entry> byVendor(String provider) {
        Table current = table;
        if (provider == null || current.byVendor().isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(current.byVendor().get(AccountPlatforms.key(provider)));
    }

    /**
     * Which accounts the plugin of {@code vendor} serves {@code model} with: those whose Base URL is a URL of this plugin
     * ({@code plugin://<owner>/...}), whose provider is the vendor, and that the plugin says it serves the model with. An
     * account of the vendor that names another plugin is not served by this one (and the other plugin does not serve the vendor):
     * the prompt of a request for the vendor's models is not for a plugin that did not register it. Nothing when no plugin
     * serves the vendor. {@code model} is passed to the plugin trimmed and in lower case. A plugin that throws serves nothing, and
     * cannot take the selection down with it.
     */
    public Predicate<ProxyAccountEntity> servingAccounts(String vendor, String model) {
        Entry entry = byVendor(vendor).orElse(null);
        if (entry == null) {
            return account -> false;
        }
        String vendorKey = AccountPlatforms.key(vendor);
        String ownerKey = ownerKey(entry.owner());
        String served = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
        PluginUpstream upstream = entry.upstream();
        return account -> AccountPlatforms.isPluginBound(account)
            && vendorKey.equals(AccountPlatforms.key(account.getProvider()))
            && ownerKey.equals(AccountPlatforms.pluginOwner(account.getBaseUrl()))
            && serves(entry, upstream, account.getAccountId(), served);
    }

    private static final long SERVES_WARNING_INTERVAL_NANOS = 60_000_000_000L;
    /** When each plugin (by owner) last had a failure of {@code serves} logged. */
    private final ConcurrentMap<String, Long> servesWarnedAt = new ConcurrentHashMap<>();

    /**
     * Asks the plugin, and takes anything it throws for "no": an exception, but also what code that is half-unloaded or broken
     * throws ({@link LinkageError} such as {@code NoClassDefFoundError} or {@code AbstractMethodError},
     * {@link StackOverflowError}, {@link AssertionError}). None of these may leave the selection of an account, which runs
     * on the request path and holds the accounts of every other vendor too.
     */
    private boolean serves(Entry entry, PluginUpstream upstream, String accountId, String model) {
        try {
            return upstream.serves(accountId, model);
        } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError failure) {
            warnServesFailed(entry, failure);
            return false;
        }
    }

    /** One line per plugin per minute, the class only: what a plugin puts in a message can hold what it is asked about. */
    private void warnServesFailed(Entry entry, Throwable failure) {
        long now = System.nanoTime();
        boolean[] due = new boolean[1];
        servesWarnedAt.compute(ownerKey(entry.owner()), (owner, last) -> {
            if (last == null || now - last >= SERVES_WARNING_INTERVAL_NANOS) {
                due[0] = true;
                return now;
            }
            return last;
        });
        if (due[0]) {
            LOG.warn("plugin upstream of {} failed to say whether it serves a model: {}", entry.owner(),
                failure.getClass().getName());
        }
    }

    private static String ownerKey(String owner) {
        return Objects.requireNonNull(owner).trim().toLowerCase(Locale.ROOT);
    }
}
