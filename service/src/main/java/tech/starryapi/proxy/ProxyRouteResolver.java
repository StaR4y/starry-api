package tech.starryapi.proxy;

import java.util.Optional;
import java.util.function.Supplier;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.platform.deepseek.DeepSeekModelCatalog;
import tech.starryapi.proxy.ProxyFacade.ResponseMode;
import tech.starryapi.proxy.ProxyFacade.UpstreamRoute;

/**
 * Decides which upstream route a mapped model takes, and which catalog facts that decision reads. Plugin models always
 * travel the OpenAI transport to their own accounts; everything else follows the catalog and the inbound protocol.
 */
final class ProxyRouteResolver {

    private final ModelCatalogProvider modelCatalog;
    private final Supplier<PluginVendorRouting> pluginVendors;

    ProxyRouteResolver(ModelCatalogProvider modelCatalog, Supplier<PluginVendorRouting> pluginVendors) {
        this.modelCatalog = modelCatalog;
        this.pluginVendors = pluginVendors;
    }

    Optional<String> pluginVendorOf(String model) {
        PluginVendorRouting routing = pluginVendors.get();
        return routing == null ? Optional.empty() : routing.vendorOf(model);
    }

    UpstreamRoute routeFor(String model, ResponseMode responseMode) {
        // Plugin models always travel through the OpenAI transport to their own plugin accounts.
        if (pluginVendorOf(model).isPresent()) {
            return UpstreamRoute.OPENAI;
        }
        String normalized = ProxyRequestShaper.routeModel(model);
        if (normalized.startsWith("anthropic/") || normalized.startsWith("anthropic-compatible/")) {
            return UpstreamRoute.ANTHROPIC;
        }
        if (normalized.startsWith("openai/")
            || normalized.startsWith("openai-compatible/")
            || normalized.startsWith("deepseek")
            || normalized.startsWith("gpt")
            || normalized.startsWith("chatgpt")
            || normalized.matches("o\\d.*")
            || isOpenAiCompatibleModel(normalized)
            || isAdminManagedOpenAiRouteSpec(normalized)) {
            return UpstreamRoute.OPENAI;
        }
        if (responseMode == ResponseMode.ANTHROPIC_MESSAGES) {
            return UpstreamRoute.ANTHROPIC;
        }
        return UpstreamRoute.KIRO;
    }

    boolean isDeepSeekRouteModel(UpstreamRoute route, String model) {
        String normalized = ProxyRequestShaper.routeModel(model);
        if (route != UpstreamRoute.OPENAI || normalized.startsWith("openai-compatible/")) {
            return false;
        }
        if (customOpenAiCompatibleSpec(normalized).isPresent()) {
            return false;
        }
        if (DeepSeekModelCatalog.canonicalModelId(normalized).startsWith("deepseek-")) {
            return true;
        }
        return catalogSpec(normalized)
            .filter(spec -> ModelCatalogProvider.ADMIN_OWNER.equals(spec.ownedBy())
                && AccountPlatforms.isDeepSeek(spec.provider()))
            .isPresent();
    }

    boolean isAdminManagedOpenAiRouteSpec(String normalizedModel) {
        return catalogSpec(normalizedModel)
            .filter(spec -> ModelCatalogProvider.ADMIN_OWNER.equals(spec.ownedBy()))
            .filter(spec -> AccountPlatforms.isDeepSeek(spec.provider())
                || AccountPlatforms.OPENAI_PROVIDER.equalsIgnoreCase(spec.provider()))
            .isPresent();
    }

    boolean isOpenAiCompatibleModel(String model) {
        String normalized = ProxyRequestShaper.routeModel(model);
        if (normalized.startsWith("openai-compatible/")) {
            return true;
        }
        String local = localModelId(normalized);
        if (local.startsWith("glm") || local.startsWith("chatglm")) {
            return true;
        }
        return customOpenAiCompatibleSpec(normalized).isPresent();
    }

    Optional<ModelDtos.ModelSpec> customOpenAiCompatibleSpec(String model) {
        String normalized = ProxyRequestShaper.routeModel(model);
        if (normalized.startsWith("openai-compatible/")) {
            return Optional.empty();
        }
        return catalogSpec(normalized).filter(this::isCustomOpenAiCompatibleSpec);
    }

    Optional<String> customOpenAiCompatibleVendor(String model) {
        return customOpenAiCompatibleSpec(model)
            .map(ModelDtos.ModelSpec::provider)
            .filter(provider -> provider != null && !provider.isBlank());
    }

    Optional<ModelDtos.ModelSpec> catalogSpec(String model) {
        String normalized = ProxyRequestShaper.routeModel(model);
        Optional<ModelDtos.ModelSpec> exact = modelCatalog.models().stream()
            .filter(spec -> ProxyRequestShaper.routeModel(spec.id()).equals(normalized))
            .findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        String compact = compactModelId(normalized);
        return modelCatalog.models().stream()
            .filter(spec -> compactModelId(ProxyRequestShaper.routeModel(spec.id())).equals(compact))
            .findFirst();
    }

    boolean isCustomOpenAiCompatibleSpec(ModelDtos.ModelSpec spec) {
        if (spec == null) {
            return false;
        }
        String format = spec.requestFormat();
        if (format != null && !format.isBlank()
            && !"OPENAI_CHAT_COMPLETIONS".equalsIgnoreCase(format)
            && !"OPENAI_RESPONSES".equalsIgnoreCase(format)) {
            return false;
        }
        return AccountPlatforms.isCustomOpenAiCompatibleProvider(
            spec.provider(),
            AccountPlatforms.OPENAI_API_KEY_AUTH
        );
    }

    static String localModelId(String model) {
        int slash = model.lastIndexOf('/');
        return slash >= 0 ? model.substring(slash + 1) : model;
    }

    static String compactModelId(String model) {
        return localModelId(model).replace("-", "").replace("_", "");
    }
}
