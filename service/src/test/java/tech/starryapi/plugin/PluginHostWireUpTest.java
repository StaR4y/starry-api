package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import tech.starryapi.account.AccountAllocationPolicyService;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginUpstreamRegistry;
import tech.starryapi.proxy.PluginVendorRouting;

/**
 * Unit tests construct these classes by hand, which hides the failures Spring reports at startup (a component with several
 * constructors and none marked for injection, two beans for the one type a plugin asks the host for). The plugins ask the
 * host for {@link PluginUpstreamRegistry} and {@link PluginEgress} by type, exactly as these lookups do.
 */
class PluginHostWireUpTest {

    @Test
    void theComponentsCanBeCreatedBySpringAndThePluginsFindTheirServicesByType() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("proxyProperties", new ProxyProperties());
            context.getBeanFactory().registerSingleton("proxyAccountRepository", mock(ProxyAccountRepository.class));
            context.getBeanFactory().registerSingleton("upstreamWebClient", WebClient.builder().build());
            context.register(DefaultModelCatalogProvider.class, PluginUpstreamHub.class, PluginUpstreamTransport.class,
                PluginEgressService.class, PluginVendorRouting.class);
            context.refresh();

            assertThat(context.getBean(PluginUpstreamRegistry.class)).isSameAs(context.getBean(PluginUpstreamHub.class));
            assertThat(context.getBean(PluginEgress.class)).isSameAs(context.getBean(PluginEgressService.class));
            assertThat(context.getBean(PluginUpstreamTransport.class).filter()).isNotNull();
            assertThat(context.getBean(PluginVendorRouting.class).vendorOf("anything")).isEmpty();
        }
    }

    private static ProxyAccountEntity pluginAccount() {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setId(1L);
        account.setAccountId("wb-1");
        account.setProvider("WorkBuddy");
        account.setAuthMethod("api-key");
        account.setBaseUrl("plugin://workbuddy/wb-1/v1");
        account.setAccessToken("placeholder");
        account.setEnabled(true);
        return account;
    }

    private static void addPoolTo(AnnotationConfigApplicationContext context) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.just(pluginAccount()));
        // What the pool asks of Spring besides the plugin table: it is built here as the container would build it.
        context.getBeanFactory().registerSingleton("allocationPolicies", mock(AccountAllocationPolicyService.class));
        context.getBeanFactory().registerSingleton("transactions", mock(ReactiveTransactionManager.class));
        context.registerBean(AccountPoolService.class, () -> new AccountPoolService(repository, null, new ProxyProperties()));
    }

    @Test
    void springGivesThePoolThePluginTableWhenThereIsOneAndTheyServeTheirAccounts() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(PluginUpstreamHub.class);
            addPoolTo(context);
            context.refresh();
            context.getBean(PluginUpstreamRegistry.class).register("workbuddy", "WorkBuddy", request -> Flux.empty());
            AccountPoolService pool = context.getBean(AccountPoolService.class);
            pool.refreshCache().block();

            assertThat(pool.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block().getAccountId())
                .isEqualTo("wb-1");
        }
    }

    @Test
    void springGivesTheRoutingThePoolSoThatItKnowsTheVendorsOfThePluginsAccounts() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(DefaultModelCatalogProvider.class, PluginUpstreamHub.class, PluginVendorRouting.class);
            addPoolTo(context);
            context.refresh();
            context.getBean(DefaultModelCatalogProvider.class).applyCustomizations(List.of(new ModelCatalogCustomization(
                "workbuddy-glm-5.2", "GLM 5.2", null, "WorkBuddy", "GLM", "glm-5.2", "OPENAI_CHAT_COMPLETIONS",
                "/v1/chat/completions", 128000, "model", true, null)));
            context.getBean(AccountPoolService.class).refreshCache().block();

            // No plugin has registered here: only the account of the pool, which points at one, says whose the model is.
            assertThat(context.getBean(PluginUpstreamHub.class).hasEverRegistered()).isFalse();
            assertThat(context.getBean(PluginVendorRouting.class).vendorOf("workbuddy-glm-5.2")).contains("WorkBuddy");
        }
    }

    @Test
    void aContextWithoutAPluginTableStillStartsThePoolAndNoAccountIsServedByAPlugin() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            addPoolTo(context);
            context.refresh();
            AccountPoolService pool = context.getBean(AccountPoolService.class);
            pool.refreshCache().block();

            assertThatThrownBy(() -> pool.selectPluginVendorAccountForPool("WorkBuddy", "workbuddy-x", "key-1", null, null).block())
                .isInstanceOf(ApiException.class);
        }
    }
}
