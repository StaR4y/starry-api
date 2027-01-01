package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.model.DefaultModelCatalogProvider;

class UpstreamDispatcherTest {

    @Test
    void pluginAccountsOnlyMeetPluginModels() {
        PluginVendorRouting plugins = new PluginVendorRouting(null, null) {
            @Override
            public Optional<String> vendorOf(String model) {
                return "workbuddy/demo".equals(model) ? Optional.of("WorkBuddy") : Optional.empty();
            }
        };
        ProxyRouteResolver routes = new ProxyRouteResolver(new DefaultModelCatalogProvider(), () -> plugins);
        UpstreamDispatcher dispatcher = new UpstreamDispatcher(null, null, null, null, null, routes, () -> plugins);

        ProxyAccountEntity pluginAccount = new ProxyAccountEntity();
        pluginAccount.setBaseUrl("plugin://workbuddy/acc-1/v1");
        ProxyAccountEntity ordinary = new ProxyAccountEntity();
        ordinary.setBaseUrl("https://api.openai.com/v1");

        assertThat(dispatcher.belongTogether(pluginAccount, "workbuddy/demo")).isTrue();
        assertThat(dispatcher.belongTogether(pluginAccount, "gpt-5.4")).isFalse();
        assertThat(dispatcher.belongTogether(ordinary, "workbuddy/demo")).isFalse();
        assertThat(dispatcher.belongTogether(ordinary, "gpt-5.4")).isTrue();
    }

    @Test
    void anthropicPrefixesAreStrippedForKiro() {
        assertThat(UpstreamDispatcher.stripAnthropicPrefix("anthropic/claude-sonnet-4.5")).isEqualTo("claude-sonnet-4.5");
        assertThat(UpstreamDispatcher.stripAnthropicPrefix("anthropic-compatible/claude-sonnet-4.5"))
            .isEqualTo("claude-sonnet-4.5");
        assertThat(UpstreamDispatcher.stripAnthropicPrefix("claude-sonnet-4.5")).isEqualTo("claude-sonnet-4.5");
    }
}
