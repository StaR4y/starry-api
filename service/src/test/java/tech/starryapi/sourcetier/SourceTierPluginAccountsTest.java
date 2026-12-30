package tech.starryapi.sourcetier;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tech.starryapi.account.ProxyAccountEntity;

/**
 * The accounts that make up the tiers of a vendor are the ones its routes use, and an account a plugin serves is used by no
 * route of the generic kind: a tier made of a vendor's family never holds one, whatever the vendor.
 */
class SourceTierPluginAccountsTest {

    private static ProxyAccountEntity account(String accountId, String provider, String baseUrl) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod("api-key");
        account.setBaseUrl(baseUrl);
        account.setEnabled(true);
        return account;
    }

    @Test
    void noVendorsFamilyOrRouteHoldsAnAccountAPluginServes() {
        ProxyAccountEntity plugin = account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1");
        ProxyAccountEntity relay = account("relay-1", "WorkBuddy", "https://relay.example/v1");

        for (String vendor : List.of("workbuddy", "openai-compatible", "openrouter", "anthropic", "openai", "deepseek", "google", "kiro", "unknown")) {
            assertThat(SourceTierSnapshot.providerFamily(vendor).test(plugin)).as("family of %s", vendor).isFalse();
            assertThat(SourceTierSnapshot.routedFor(vendor).test(plugin)).as("routes to %s", vendor).isFalse();
        }
        assertThat(SourceTierSnapshot.providerFamily("workbuddy").test(relay)).as("an ordinary compatible key is still in it").isTrue();
        assertThat(SourceTierSnapshot.routedFor("openrouter").test(relay)).isTrue();
    }
}
