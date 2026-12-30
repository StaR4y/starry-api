package tech.starryapi.proxy.tier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ModelPoolKeyResolver;
import tech.starryapi.account.allocation.AccountAllocationCategory;
import tech.starryapi.model.BillingQuote;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogCustomization;
import tech.starryapi.model.ModelPricingService;
import tech.starryapi.payment.PaymentSettingsService;
import tech.starryapi.sourcetier.SourceTierRegistry;
import tech.starryapi.sourcetier.SourceTierSnapshot;
import tech.starryapi.sourcetier.SourceTierSnapshot.Tier;
import tech.starryapi.sourcetier.SourceTierSnapshot.VendorConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A model a plugin serves is the model of a vendor of its own (the provider it is listed under), so a deployment that has
 * source tiers for other vendors plans it as it plans any vendor without a configuration: it is not tiered, and no account
 * is looked at. Its accounts are in no tier of any vendor either way (their Base URL is plugin://..., see PoolCell).
 */
class DefaultSourceTierPlannerPluginVendorTest {

    private static final String MODEL = "workbuddy-glm-5.2";

    private final ObjectMapper mapper = new ObjectMapper();
    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final SourceTierRegistry registry = mock(SourceTierRegistry.class);
    private final AccountPoolService accountPool = mock(AccountPoolService.class);
    private final PaymentSettingsService payments = mock(PaymentSettingsService.class);
    private final ModelPricingService pricing = mock(ModelPricingService.class);

    private DefaultSourceTierPlanner planner() {
        catalog.applyCustomizations(List.of(new ModelCatalogCustomization(MODEL, "GLM 5.2", null, "WorkBuddy", "GLM", "glm-5.2",
            "OPENAI_CHAT_COMPLETIONS", "/v1/chat/completions", 128000, "model", true, null)));
        when(pricing.billingQuote(anyString(), anyBoolean(), any())).thenReturn(Mono.just(new BillingQuote(
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)));
        return new DefaultSourceTierPlanner(registry, new ModelPoolKeyResolver(catalog), catalog, accountPool, payments, pricing,
            TierSessionBindings.disabled());
    }

    private TierPlanRequest request() {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", MODEL);
        body.putArray("messages").addObject().put("role", "user").put("content", "hi");
        body.put("max_tokens", 4096);
        // What the facade tells the planner of a model of a custom vendor on the OpenAI route.
        return new TierPlanRequest("request-1", MODEL, MODEL, "OpenAI-compatible", TierRoute.OPENAI, false, true, false, true,
            false, true, body, null, false, null, null);
    }

    @Test
    void aPluginsModelIsNotTieredWhileOtherVendorsHaveTiersAndNoAccountIsLookedAt() {
        Tier official = new Tier("anthropic", "official", 1, "Official", BigDecimal.ONE,
            EnumSet.of(AccountAllocationCategory.OFFICIAL_API_KEY), true, true, null);
        when(registry.snapshot()).thenReturn(SourceTierSnapshot.of(3L,
            List.of(new VendorConfig("anthropic", true, false, false, true, 16, true, 3L)), List.of(official), List.of(), List.of(), List.of()));

        TierPlan plan = planner().plan(request()).block();

        assertThat(plan).isSameAs(TierPlan.UNTIERED);
        verifyNoInteractions(accountPool, payments);
    }

    @Test
    void theModelBelongsToTheVendorOfItsProviderAndNotToTheGenericCompatibleOne() {
        // The planner names the vendor by the catalog's provider of the model, "workbuddy", whatever the facade's hint says.
        planner();

        assertThat(new ModelPoolKeyResolver(catalog).resolve(MODEL, MODEL, "OpenAI-compatible").provider()).isEqualTo("workbuddy");
    }

    @Test
    void aDeploymentWithoutAnyTierConfigurationGivesTheSameUntieredPlan() {
        when(registry.snapshot()).thenReturn(SourceTierSnapshot.EMPTY);

        assertThat(planner().plan(request()).block()).isSameAs(TierPlan.UNTIERED);
        verifyNoInteractions(accountPool, payments);
    }
}
