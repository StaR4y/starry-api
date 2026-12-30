package tech.starryapi.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.apikey.ApiKeyPrincipal;
import tech.starryapi.apikey.ApiKeyService;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.ApiException;
import tech.starryapi.payment.PaymentSettingsService;
import tech.starryapi.payment.PaymentSettingsService.PaymentConfig;
import tech.starryapi.sourcetier.SourceTierModelListing;
import tools.jackson.databind.json.JsonMapper;

/** {@code GET /v1/models}: untouched while no tiers are in use, priced under the first tier of a tiered vendor otherwise. */
class ModelCatalogControllerTest {

    private static final AdminPrincipal ADMIN = new AdminPrincipal(
        "admin-1", "root", "ADMIN", Instant.now().plusSeconds(3600), false
    );

    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
    private final ModelPricingService pricing = new ModelPricingService(
        ModelPricingServiceTestSupport.repository(),
        JsonMapper.builder().findAndAddModules().build(),
        new OfficialModelPricingService(WebClient.builder().build(), JsonMapper.builder().build(), new OfficialModelPricingProperties()),
        catalog);
    private final PaymentSettingsService payments = mock(PaymentSettingsService.class);
    private final SourceTierModelListing tiers = mock(SourceTierModelListing.class);
    private final ApiKeyService apiKeyService = mock(ApiKeyService.class);
    private final AdminAuth adminAuth = mock(AdminAuth.class);
    private final ModelCatalogController controller = new ModelCatalogController(catalog, pricing, payments, tiers, apiKeyService, adminAuth);

    private ModelDtos.ModelListResponse listed() {
        return listed(null);
    }

    private ModelDtos.ModelListResponse listed(MockServerWebExchange exchange) {
        when(payments.config()).thenReturn(Mono.just(new PaymentConfig(false, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO,
            30, 3, List.of("alipay"), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, "", "", "", "", "", "", "",
            "popup", false, new BigDecimal("0.10"), 10, null, null)));
        return controller.models(exchange).block().getBody();
    }

    @Test
    void whenNoTiersAreInUseTheListIsThePricedCatalogAndNoModelHasSourceTiers() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);

        ModelDtos.ModelListResponse response = listed();

        ModelDtos.ModelListResponse before = pricing.applyPublicPricing(catalog.modelList(0L), BigDecimal.ONE).block();
        assertThat(response.data()).hasSameSizeAs(before.data());
        for (int i = 0; i < before.data().size(); i++) {
            assertThat(response.data().get(i)).usingRecursiveComparison().ignoringFields("created")
                .isEqualTo(before.data().get(i));
        }
        assertThat(response.data()).allSatisfy(item -> assertThat(item.sourceTiers()).isNull());
    }

    @Test
    void aTieredVendorsModelsAreListedAtTheirFirstTierAndTheOtherVendorsAreNot() {
        when(tiers.current()).thenReturn(item -> item.id().startsWith("claude-")
            ? Optional.of(new ModelTierListing.Listing(new BigDecimal("0.5"), List.of(
                new ModelTierListing.Tier("kiro", 2, "kiro", new BigDecimal("0.5"), true))))
            : Optional.empty());

        ModelDtos.ModelListResponse response = listed();

        ModelDtos.ModelListItem claude = response.data().stream().filter(item -> item.id().equals("claude-sonnet-4.5")).findFirst().orElseThrow();
        ModelDtos.ModelListItem gpt = response.data().stream().filter(item -> item.id().equals("gpt-5.4")).findFirst().orElseThrow();
        assertThat(claude.inputPricePerMillionTokens()).isEqualByComparingTo("1.5");
        assertThat(claude.sourceTiers()).singleElement().satisfies(tier -> assertThat(tier.id()).isEqualTo("kiro"));
        assertThat(gpt.sourceTiers()).isNull();
        assertThat(gpt.inputPricePerMillionTokens()).isEqualByComparingTo(
            pricing.applyPublicPricing(catalog.modelList(0L), BigDecimal.ONE).block().data().stream()
                .filter(item -> item.id().equals("gpt-5.4")).findFirst().orElseThrow().inputPricePerMillionTokens());
    }

    @Test
    void filtersModelsToTheApiKeysProviderWhenBearerProxyKeyIsSuppliedCaseInsensitively() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);
        when(apiKeyService.authenticateForModelListing(any())).thenReturn(Mono.just(new ApiKeyPrincipal(
            "key-1", "u-1", "USER", "Anthropic key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "Anthropic", false, "BALANCE", "auto", List.of()
        )));

        MockServerWebExchange exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "bearer sk-test-key-123"));
        ModelDtos.ModelListResponse response = listed(exchange);

        assertThat(response.data()).isNotEmpty();
        assertThat(response.data()).allSatisfy(item -> assertThat(item.provider()).isEqualTo("Anthropic"));
        assertThat(response.models()).hasSameSizeAs(response.data());
    }

    @Test
    void filtersModelsToTheApiKeysAllowedModelSubsetWhenConfigured() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);
        when(apiKeyService.authenticateForModelListing(any())).thenReturn(Mono.just(new ApiKeyPrincipal(
            "key-2", "u-1", "USER", "Pinned OpenAI key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "OpenAI", false, "BALANCE", "auto", List.of("gpt-5.4", "gpt-5.3-codex")
        )));

        MockServerWebExchange exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header("X-Api-Key", "sk-test-key-456"));
        ModelDtos.ModelListResponse response = listed(exchange);

        assertThat(response.data()).extracting(ModelDtos.ModelListItem::id)
            .containsExactlyInAnyOrder("gpt-5.4", "openai/gpt-5.4", "gpt-5.3-codex", "openai/gpt-5.3-codex");
    }

    @Test
    void returnsFullCatalogOnlyWhenAdminAuthVerifiesSessionOrStaticAdminToken() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);
        when(adminAuth.verifyAllowFirstLogin(any())).thenReturn(ADMIN);

        MockServerWebExchange sessionExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "Bearer adm-session-token"));
        MockServerWebExchange staticAdminExchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "Bearer static-admin-secret"));

        ModelDtos.ModelListResponse fromSession = listed(sessionExchange);
        ModelDtos.ModelListResponse fromAdmin = listed(staticAdminExchange);

        assertThat(fromSession.data()).extracting(ModelDtos.ModelListItem::provider)
            .contains("OpenAI", "Anthropic", "Google", "DeepSeek");
        assertThat(fromAdmin.data()).hasSameSizeAs(fromSession.data());
        verify(apiKeyService, never()).authenticateForModelListing(any());
    }

    @Test
    void rejectsForgedAdminTokenOrForgedAdminSessionWithoutBypassingAuth() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);
        doThrow(new ApiException(HttpStatus.UNAUTHORIZED, "ADMIN_UNAUTHORIZED", "Invalid admin token"))
            .when(adminAuth).verifyAllowFirstLogin(any());

        MockServerWebExchange forgedHeader = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header("X-Admin-Token", "forged-token"));
        MockServerWebExchange forgedSession = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "Bearer adm-forged"));

        assertThatThrownBy(() -> listed(forgedHeader))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> listed(forgedSession))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        verify(apiKeyService, never()).authenticateForModelListing(any());
    }

    @Test
    void rejectsInvalidOrEmptyBearerProxyApiKeyOnModelListing() {
        when(tiers.current()).thenReturn(ModelTierListing.NONE);
        doThrow(new ApiException(HttpStatus.UNAUTHORIZED, "ADMIN_UNAUTHORIZED", "Invalid admin token"))
            .when(adminAuth).verifyAllowFirstLogin(any());
        when(apiKeyService.authenticateForModelListing(any()))
            .thenReturn(Mono.error(new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid API key")));

        MockServerWebExchange invalidKey = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "Bearer sk-invalid"));
        MockServerWebExchange emptyBearer = MockServerWebExchange.from(
            MockServerHttpRequest.get("/v1/models").header(HttpHeaders.AUTHORIZATION, "Bearer   "));

        assertThatThrownBy(() -> listed(invalidKey))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> listed(emptyBearer))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }
}
