package tech.starryapi.proxy;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Thread-safe provider list keyed by owner. Registration and revocation happen on plugin lifecycle threads while reads
 * happen on request threads, so the list is copy-on-write and reads are wait-free; plugins are few, so the copy cost on
 * register is irrelevant.
 */
@Component
public class PromptInjectionHub implements PromptInjectionRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(PromptInjectionHub.class);

    /** Two registrations are the same when the provider is the same object: its own equals is the plugin's code. */
    private record Entry(String owner, PromptInjectionProvider provider) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Entry entry && owner.equals(entry.owner) && provider == entry.provider;
        }

        @Override
        public int hashCode() {
            return 31 * owner.hashCode() + System.identityHashCode(provider);
        }
    }

    private final CopyOnWriteArrayList<Entry> entries = new CopyOnWriteArrayList<>();

    @Override
    public void register(String owner, PromptInjectionProvider provider) {
        if (provider == null) {
            return;
        }
        Entry entry = new Entry(owner == null ? "" : owner, provider);
        if (entries.addIfAbsent(entry)) {
            LOG.info("prompt injection provider registered: owner={} type={}", entry.owner(),
                provider.getClass().getName());
        }
    }

    @Override
    public void unregister(PromptInjectionProvider provider) {
        if (provider != null && entries.removeIf(entry -> entry.provider() == provider)) {
            LOG.info("prompt injection provider unregistered: type={}", provider.getClass().getName());
        }
    }

    @Override
    public void revoke(String owner) {
        String key = owner == null ? "" : owner;
        int before = entries.size();
        entries.removeIf(entry -> entry.owner().equals(key));
        int removed = before - entries.size();
        if (removed > 0) {
            LOG.info("prompt injection providers revoked for owner={}: {}", key, removed);
        }
    }

    @Override
    public List<PromptInjectionProvider> providers() {
        return entries.stream().map(Entry::provider).toList();
    }
}
