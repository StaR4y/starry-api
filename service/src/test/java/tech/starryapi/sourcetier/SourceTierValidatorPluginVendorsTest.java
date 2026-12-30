package tech.starryapi.sourcetier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ModelPoolKeyResolver;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginVendorRouting;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The vendors an administrator can keep tiers for are the providers of the model catalog, and not the ones a plugin serves: a
 * plugin's models are never planned over tiers, so a configuration saved for its vendor would only look as if it did something.
 */
class SourceTierValidatorPluginVendorsTest {

    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final PluginUpstreamHub hub = new PluginUpstreamHub();
    private final PluginVendorRouting routing = new PluginVendorRouting(catalog, hub);
    private final SourceTierValidator validator;

    SourceTierValidatorPluginVendorsTest() {
        catalog.applyCustomizations(List.of(model("workbuddy-glm-5.2", "WorkBuddy"), model("or-kimi", "OpenRouter")));
        validator = new SourceTierValidator(catalog, new ModelPoolKeyResolver(catalog), new SourceTierRuntimeInfo());
        validator.hidePluginVendorsOf(routing);
    }

    private static ModelCatalogCustomization model(String id, String provider) {
        return new ModelCatalogCustomization(id, id, null, provider, "Other", id, "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions",
            128000, "model", true, null);
    }

    private static PluginUpstream plugin() {
        return new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                return Flux.empty();
            }
        };
    }

    private static ProxyAccountEntity account(String accountId, String provider, String baseUrl) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(provider);
        account.setAuthMethod("api-key");
        account.setBaseUrl(baseUrl);
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    private void routingKnowsTheAccounts(ProxyAccountEntity... accounts) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(accounts));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        pool.refreshCache().block();
        ReflectionTestUtils.setField(routing, "accounts", pool);
    }

    @Test
    void whereNoPluginIsKnownEveryVendorOfTheCatalogIsListed() {
        assertThat(validator.catalogVendors()).containsKeys("anthropic", "openai", "google", "deepseek", "workbuddy", "openrouter");
    }

    @Test
    void aVendorThatAPluginServesIsNotListedAndTheOthersAre() {
        hub.register("workbuddy", "WorkBuddy", plugin());

        assertThat(validator.catalogVendors()).doesNotContainKey("workbuddy")
            .containsKeys("anthropic", "openai", "google", "deepseek", "openrouter");
    }

    @Test
    void aVendorWhosePluginStoppedIsStillNotListed() {
        PluginUpstream running = plugin();
        hub.register("workbuddy", "WorkBuddy", running);
        hub.unregister(running);

        assertThat(validator.catalogVendors()).doesNotContainKey("workbuddy").containsKey("openrouter");
    }

    @Test
    void aVendorWhoseAccountsPointAtAPluginIsNotListedAfterARestartInWhichThePluginDidNotStart() {
        routingKnowsTheAccounts(account("wb-1", "WorkBuddy", "plugin://workbuddy/wb-1/v1"),
            account("or-1", "OpenRouter", "https://openrouter.ai/api/v1"));

        assertThat(validator.catalogVendors()).doesNotContainKey("workbuddy").containsKey("openrouter");
    }

    @Test
    void aBuiltInVendorIsListedWhateverAnAccountOfItSaysItsBaseUrlIs() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        routingKnowsTheAccounts(account("odd-1", "OpenAI", "plugin://workbuddy/odd-1/v1"));

        assertThat(validator.catalogVendors()).containsKeys("openai", "anthropic", "google", "deepseek");
    }

    @Test
    void springGivesTheValidatorTheRoutingWhenThereIsOne() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DefaultModelCatalogProvider.class);
            context.registerBean(ModelPoolKeyResolver.class);
            context.registerBean(SourceTierRuntimeInfo.class, SourceTierRuntimeInfo::new);
            context.registerBean(SourceTierValidator.class);
            context.registerBean(PluginUpstreamHub.class);
            context.registerBean(PluginVendorRouting.class);
            context.refresh();
            context.getBean(DefaultModelCatalogProvider.class).applyCustomizations(List.of(model("workbuddy-glm-5.2", "WorkBuddy")));
            context.getBean(PluginUpstreamHub.class).register("workbuddy", "WorkBuddy", plugin());

            assertThat(context.getBean(SourceTierValidator.class).catalogVendors()).doesNotContainKey("workbuddy").containsKey("openai");
        }
    }

    @Test
    void aValidatorWithoutTheRoutingListsEveryVendor() {
        hub.register("workbuddy", "WorkBuddy", plugin());
        SourceTierValidator plain = new SourceTierValidator(catalog, new ModelPoolKeyResolver(catalog), new SourceTierRuntimeInfo());

        assertThat(plain.catalogVendors()).containsKeys("workbuddy", "openrouter");
    }
}
