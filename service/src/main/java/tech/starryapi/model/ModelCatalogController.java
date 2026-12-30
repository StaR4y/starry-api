package tech.starryapi.model;

import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tech.starryapi.apikey.ApiKeyService;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.payment.PaymentSettingsService;
import tech.starryapi.proxy.ModelProviderAccessPolicy;
import tech.starryapi.sourcetier.SourceTierModelListing;

@RestController
public class ModelCatalogController implements ModelCatalogApi {

    private static final String ADMIN_SESSION_PREFIX = "adm-";

    private final ModelCatalogProvider modelCatalog;
    private final ModelPricingService modelPricingService;
    private final PaymentSettingsService paymentSettingsService;
    private final SourceTierModelListing tierListing;
    private final ApiKeyService apiKeyService;
    private final AdminAuth adminAuth;

    public ModelCatalogController(
        ModelCatalogProvider modelCatalog,
        ModelPricingService modelPricingService,
        PaymentSettingsService paymentSettingsService,
        SourceTierModelListing tierListing
    ) {
        this(modelCatalog, modelPricingService, paymentSettingsService, tierListing, null, null);
    }

    @Autowired
    public ModelCatalogController(
        ModelCatalogProvider modelCatalog,
        ModelPricingService modelPricingService,
        PaymentSettingsService paymentSettingsService,
        SourceTierModelListing tierListing,
        ApiKeyService apiKeyService,
        AdminAuth adminAuth
    ) {
        this.modelCatalog = modelCatalog;
        this.modelPricingService = modelPricingService;
        this.paymentSettingsService = paymentSettingsService;
        this.tierListing = tierListing;
        this.apiKeyService = apiKeyService;
        this.adminAuth = adminAuth;
    }

    public Mono<ResponseEntity<ModelDtos.ModelListResponse>> models() {
        return models(null);
    }

    @Override
    public Mono<ResponseEntity<ModelDtos.ModelListResponse>> models(ServerWebExchange exchange) {
        ModelDtos.ModelListResponse fullList = modelCatalog.modelList(Instant.now().getEpochSecond());
        Mono<ModelDtos.ModelListResponse> scopedList = resolveScopedList(exchange, fullList);
        return scopedList
            .flatMap(modelList -> paymentSettingsService.config()
                .flatMap(config -> modelPricingService.applyPublicPricing(modelList, config.apiBillingMultiplier(), tierListing.current())))
            .map(ResponseEntity::ok);
    }

    /**
     * Authenticates credentialed requests strictly:
     * - Explicit {@code X-Api-Key} or {@code x-goog-api-key} always authenticates as a proxy API key and scopes models.
     * - Explicit {@code X-Admin-Token} or {@code Bearer adm-...} is verified via {@link AdminAuth} (no unverified bypass).
     * - Any other {@code Authorization} header tries {@link ApiKeyService#authenticateForModelListing}, allowing a real
     *   configured static admin token only when verified by {@link AdminAuth}.
     * - Unauthenticated requests (no credential headers at all) receive the public catalog.
     */
    private Mono<ModelDtos.ModelListResponse> resolveScopedList(
        ServerWebExchange exchange,
        ModelDtos.ModelListResponse fullList
    ) {
        if (exchange == null || apiKeyService == null) {
            return Mono.just(fullList);
        }
        HttpHeaders headers = exchange.getRequest().getHeaders();
        if (hasHeader(headers, "X-Api-Key") || hasHeader(headers, "x-goog-api-key")) {
            return apiKeyService.authenticateForModelListing(exchange)
                .map(principal -> ModelProviderAccessPolicy.filterModelList(principal, fullList));
        }
        boolean hasAdminHeader = hasHeader(headers, "X-Admin-Token");
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        boolean hasAuthHeader = authorization != null && !authorization.isBlank();
        if (!hasAdminHeader && !hasAuthHeader) {
            return Mono.just(fullList);
        }
        String bearerToken = extractBearerToken(authorization);
        if (hasAdminHeader || (bearerToken != null && bearerToken.startsWith(ADMIN_SESSION_PREFIX))) {
            if (adminAuth != null) {
                return Mono.fromCallable(() -> {
                    adminAuth.verifyAllowFirstLogin(exchange);
                    return fullList;
                });
            }
            return Mono.just(fullList);
        }
        // Static admin token (if configured) verified via AdminAuth; everything else is a proxy API key.
        if (adminAuth != null && bearerToken != null && !bearerToken.startsWith("sk-")) {
            try {
                adminAuth.verifyAllowFirstLogin(exchange);
                return Mono.just(fullList);
            } catch (RuntimeException ignored) {
                // Not a valid admin token; fall through to proxy API key authentication (returns 401 if invalid).
            }
        }
        return apiKeyService.authenticateForModelListing(exchange)
            .map(principal -> ModelProviderAccessPolicy.filterModelList(principal, fullList));
    }

    private static boolean hasHeader(HttpHeaders headers, String name) {
        String value = headers.getFirst(name);
        return value != null && !value.isBlank();
    }

    private static String extractBearerToken(String authorization) {
        if (authorization == null || authorization.length() < 7 || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        return authorization.substring(7).trim();
    }
}
