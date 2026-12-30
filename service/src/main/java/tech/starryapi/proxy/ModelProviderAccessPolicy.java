package tech.starryapi.proxy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import tech.starryapi.apikey.ApiKeyPrincipal;
import tech.starryapi.common.ApiException;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.platform.catalog.PlatformModelCatalogSupport;

public final class ModelProviderAccessPolicy {

    private static final String ALL_PROVIDERS = "*";

    private ModelProviderAccessPolicy() {
    }

    public static void verify(
        ModelCatalogProvider catalog,
        ApiKeyPrincipal principal,
        String requestedModel,
        String mappedModel
    ) {
        String allowedProvider = principal == null ? ALL_PROVIDERS : principal.modelProvider();
        boolean providerRestricted = allowedProvider != null && !allowedProvider.isBlank() && !ALL_PROVIDERS.equals(allowedProvider);
        ModelDtos.ModelSpec resolvedRequested = null;
        if (providerRestricted) {
            resolvedRequested = requireProvider(catalog, requestedModel, allowedProvider, false);
            if (mappedModel != null && !mappedModel.equalsIgnoreCase(requestedModel)) {
                requireProvider(catalog, mappedModel, allowedProvider, true);
            }
        }
        List<String> allowedModels = principal == null ? List.of() : principal.allowedModels();
        if (allowedModels != null && !allowedModels.isEmpty()) {
            String effectiveProvider = resolvedRequested != null ? resolvedRequested.provider() : allowedProvider;
            requireAllowedModel(catalog, requestedModel, effectiveProvider, allowedModels);
        }
    }

    /** Filters {@code /v1/models} items to the models the authenticated API key is allowed to call. */
    public static ModelDtos.ModelListResponse filterModelList(
        ApiKeyPrincipal principal,
        ModelDtos.ModelListResponse list
    ) {
        if (principal == null || list == null) {
            return list;
        }
        String allowedProvider = principal.modelProvider();
        boolean providerRestricted = allowedProvider != null && !allowedProvider.isBlank() && !ALL_PROVIDERS.equals(allowedProvider);
        List<String> allowedModels = principal.allowedModels();
        boolean modelsRestricted = allowedModels != null && !allowedModels.isEmpty();
        if (!providerRestricted && !modelsRestricted) {
            return list;
        }
        Set<String> allowedCanonical = canonicalAllowedSet(allowedModels, allowedProvider);
        List<ModelDtos.ModelListItem> filtered = list.data().stream()
            .filter(item -> !providerRestricted
                || PlatformModelCatalogSupport.sameCatalogProvider(allowedProvider, item.provider()))
            .filter(item -> !modelsRestricted || matchesAllowedItem(item.id(), item.provider(), allowedCanonical))
            .toList();
        return new ModelDtos.ModelListResponse(list.object(), filtered, filtered);
    }

    private static ModelDtos.ModelSpec requireProvider(
        ModelCatalogProvider catalog,
        String modelId,
        String allowedProvider,
        boolean mapped
    ) {
        ModelDtos.ModelSpec model = findModel(catalog, modelId).orElseThrow(() -> new ApiException(
            HttpStatus.BAD_REQUEST,
            mapped ? "MAPPED_MODEL_NOT_AVAILABLE" : "MODEL_NOT_AVAILABLE",
            mapped
                ? "Mapped model does not exist in the enabled model catalog"
                : "Requested model does not exist in the enabled model catalog"
        ));
        if (!PlatformModelCatalogSupport.sameCatalogProvider(allowedProvider, model.provider())) {
            throw new ApiException(
                HttpStatus.FORBIDDEN,
                "API_KEY_MODEL_PROVIDER_FORBIDDEN",
                "This API key can only call models in provider " + allowedProvider
            );
        }
        return model;
    }

    private static void requireAllowedModel(
        ModelCatalogProvider catalog,
        String requestedModel,
        String provider,
        List<String> allowedModels
    ) {
        Set<String> allowedCanonical = canonicalAllowedSet(allowedModels, provider);
        if (matchesAllowedItem(requestedModel, provider, allowedCanonical)) {
            return;
        }
        // Only OpenAI fast-mode aliases (e.g. gpt-5.4-fast -> gpt-5.4) may inherit base-model allowlist permission,
        // and only when the -fast ID is not itself an independent catalog entry.
        String exact = normalizeExactId(requestedModel);
        if (isOpenAiFastVariant(exact) && findExactModel(catalog, exact).isEmpty()) {
            String base = exact.substring(0, exact.length() - "-fast".length());
            if (matchesAllowedItem(base, provider, allowedCanonical)) {
                return;
            }
        }
        throw new ApiException(
            HttpStatus.FORBIDDEN,
            "API_KEY_MODEL_FORBIDDEN",
            "This API key is not allowed to call model " + requestedModel
        );
    }

    private static Set<String> canonicalAllowedSet(List<String> allowedModels, String provider) {
        if (allowedModels == null || allowedModels.isEmpty()) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String model : allowedModels) {
            String exact = normalizeExactId(model);
            if (!exact.isEmpty()) {
                set.add(exact);
                String stripped = stripSameProviderPrefix(exact, provider);
                if (!stripped.isEmpty()) {
                    set.add(stripped);
                }
            }
        }
        return set;
    }

    private static boolean matchesAllowedItem(String candidateId, String provider, Set<String> allowedCanonical) {
        String exact = normalizeExactId(candidateId);
        if (exact.isEmpty()) {
            return false;
        }
        if (allowedCanonical.contains(exact)) {
            return true;
        }
        String stripped = stripSameProviderPrefix(exact, provider);
        return !stripped.isEmpty() && allowedCanonical.contains(stripped);
    }

    private static Optional<ModelDtos.ModelSpec> findModel(ModelCatalogProvider catalog, String modelId) {
        String exact = normalizeExactId(modelId);
        Optional<ModelDtos.ModelSpec> direct = findExactModel(catalog, exact);
        if (direct.isPresent()) {
            return direct;
        }
        // Match ProxyFacade.isFastOpenAiModel: only OpenAI models support the -fast suffix alias.
        if (isOpenAiFastVariant(exact)) {
            String base = exact.substring(0, exact.length() - "-fast".length());
            return findExactModel(catalog, base);
        }
        return Optional.empty();
    }

    private static Optional<ModelDtos.ModelSpec> findExactModel(ModelCatalogProvider catalog, String normalizedExact) {
        if (normalizedExact.isEmpty()) {
            return Optional.empty();
        }
        return catalog.models().stream()
            .filter(model -> normalizeExactId(model.id()).equals(normalizedExact))
            .findFirst();
    }

    /** Strips only the prefix belonging to {@code provider}, never cross-provider prefixes. */
    private static String stripSameProviderPrefix(String normalizedExact, String provider) {
        if (provider == null || provider.isBlank() || ALL_PROVIDERS.equals(provider)) {
            return normalizedExact;
        }
        String canonical = PlatformModelCatalogSupport.canonicalCatalogProvider(provider).toLowerCase(Locale.ROOT);
        return switch (canonical) {
            case "openai" -> stripPrefix(normalizedExact, "openai/");
            case "anthropic", "claude" -> stripPrefix(normalizedExact, "anthropic/");
            case "google", "gemini" -> {
                String s = stripPrefix(normalizedExact, "google/");
                yield s.equals(normalizedExact) ? stripPrefix(normalizedExact, "gemini/") : s;
            }
            case "deepseek" -> stripPrefix(normalizedExact, "deepseek/");
            default -> normalizedExact;
        };
    }

    private static String stripPrefix(String value, String prefix) {
        return value.startsWith(prefix) ? value.substring(prefix.length()) : value;
    }

    private static boolean isOpenAiFastVariant(String normalizedExact) {
        if (!normalizedExact.endsWith("-fast") || normalizedExact.length() <= "-fast".length()) {
            return false;
        }
        String local = normalizedExact.startsWith("openai/")
            ? normalizedExact.substring("openai/".length())
            : normalizedExact;
        String base = local.substring(0, local.length() - "-fast".length());
        return base.startsWith("gpt") || base.startsWith("chatgpt") || base.matches("o\\d.*");
    }

    private static String normalizeExactId(String modelId) {
        String normalized = modelId == null ? "" : modelId.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("starry/")) {
            normalized = normalized.substring("starry/".length());
        }
        return normalized;
    }
}
