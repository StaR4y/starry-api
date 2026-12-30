package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;
import tech.starryapi.proxy.PromptInjectionHub;
import tech.starryapi.proxy.PromptInjectionProvider;
import tech.starryapi.proxy.PromptInjectionSection;
import tech.starryapi.proxy.PromptInjectionTarget;

class PromptInjectionRegistryViewTest {
    /** Says it is equal to everything: a plugin's own equals must not decide whose provider is whose. */
    private static final class Provider implements PromptInjectionProvider {
        @Override public List<PromptInjectionSection> sections(PromptInjectionTarget target) { return List.of(); }
        @Override public boolean equals(Object other) { return true; }
        @Override public int hashCode() { return 1; }
    }

    private final PluginLogs logs = new PluginLogs();
    private final PluginStore store = mock(PluginStore.class);
    private final List<PluginAuditEntry> rows = PluginTestSupport.collectRows(store);
    private final PluginAudit audit = PluginTestSupport.audit(store, logs);
    private final PromptInjectionHub hub = new PromptInjectionHub();
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final PromptInjectionRegistryView view = view("sample");

    private PromptInjectionRegistryView view(String plugin) {
        return new PromptInjectionRegistryView(hub, plugin, active::get, PluginTestSupport.observer(plugin, audit, logs));
    }

    private List<PluginAuditEntry> rows() { audit.flush(); return rows; }

    @Test void whatItRegistersIsFiledUnderItsOwnIdWhateverItPasses() {
        for (String owner : new String[] {null, "", "  ", "sample", "SAMPLE", " sample "}) {
            var provider = new Provider();
            view.register(owner, provider);
            assertThat(hub.providers()).as("owner %s", owner).anyMatch(known -> known == provider);
            hub.revoke("sample");
            assertThat(hub.providers()).as("the host finds it by the id of the plugin, also for owner %s", owner).isEmpty();
        }
        view.register(new Provider());
        hub.revoke("sample");
        assertThat(hub.providers()).as("the old way of registering, without an owner").isEmpty();
    }

    @Test void itCanNotActForAnotherPlugin() {
        var theirs = new Provider();
        view("other").register("other", theirs);
        assertThatThrownBy(() -> view.register("other", new Provider())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> view.revoke("other")).isInstanceOf(IllegalArgumentException.class);
        view.unregister(theirs);
        assertThat(hub.providers()).hasSize(1).allMatch(known -> known == theirs);
        assertThat(view.providers()).as("nor see its provider, which could be called with any prompt").isEmpty();
        assertThat(rows()).filteredOn(row -> row.outcome() == Outcome.DENIED).hasSize(2).allSatisfy(row -> {
            assertThat(row.pluginId()).isEqualTo("sample");
            assertThat(row.errorCode()).isEqualTo("INVALID_REQUEST");
        });
    }

    @Test void itListsAndTakesAwayWhatItRegistered() {
        var first = new Provider(); var second = new Provider();
        assertThat(view.isEmpty()).isTrue();
        view.register("sample", first);
        view.register("sample", second);
        view.register("sample", null);
        assertThat(view.providers()).hasSize(2);
        assertThat(view.isEmpty()).isFalse();
        view.unregister(first);
        view.unregister(first);
        view.unregister(null);
        assertThat(view.providers()).singleElement().isSameAs(second);
        assertThat(hub.providers()).singleElement().isSameAs(second);
        view.revoke(null);
        assertThat(hub.providers()).isEmpty();
        assertThat(view.isEmpty()).isTrue();
        assertThat(rows()).extracting(PluginAuditEntry::action, PluginAuditEntry::operation, PluginAuditEntry::calls).containsExactly(
            tuple(Action.REGISTER_INJECTION, "PromptInjectionRegistry.register", 2L), tuple(Action.UNREGISTER_INJECTION, "PromptInjectionRegistry.unregister", 1L),
            tuple(Action.UNREGISTER_INJECTION, "PromptInjectionRegistry.revoke", 1L));
        assertThat(rows().getFirst().target()).isEqualTo(Provider.class.getName());
    }

    /** The host takes away what a plugin has registered once. What the plugin registers in that moment must not stay behind. */
    @Test void whatIsRegisteredWhileThePluginIsTakenDownDoesNotStay() {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var late = new PromptInjectionRegistryView(hub, "sample", () -> asked.getAndIncrement() == 0, PluginTestSupport.observer("sample", audit, logs));
        var theirs = new Provider();
        view("other").register("other", theirs);
        assertThatThrownBy(() -> late.register("sample", new Provider())).isInstanceOf(IllegalStateException.class);
        assertThat(hub.providers()).singleElement().isSameAs(theirs);
        assertThat(late.isEmpty()).isTrue();
        assertThat(rows()).last().extracting(PluginAuditEntry::outcome, PluginAuditEntry::errorCode).containsExactly(Outcome.DENIED, "PLUGIN_REVOKED");
    }

    @Test void aPluginThatHasBeenTakenDownRegistersNothingAndCanStillTakeAway() {
        var provider = new Provider();
        view.register("sample", provider);
        active.set(false);
        assertThatThrownBy(() -> view.register("sample", new Provider())).isInstanceOf(IllegalStateException.class);
        assertThat(hub.providers()).hasSize(1);
        view.unregister(provider);
        assertThat(hub.providers()).isEmpty();
    }
}
