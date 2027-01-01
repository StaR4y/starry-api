package tech.starryapi.proxy;

import java.util.Locale;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.platform.anthropic.AnthropicUpstreamClient;
import tech.starryapi.platform.core.PlatformCompletionResult;
import tech.starryapi.platform.kiro.KiroPayloadFactory;
import tech.starryapi.platform.kiro.KiroUpstreamClient;
import tech.starryapi.platform.openai.OpenAiRequestAdapter;
import tech.starryapi.platform.openai.OpenAiUpstreamClient;
import tech.starryapi.proxy.ProxyFacade.UpstreamRoute;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Sends one already-selected account the request in the format that account's upstream speaks. The facade still picks
 * the account, records the outcome and retries; this class only owns the vendor call.
 */
final class UpstreamDispatcher {

    private final KiroPayloadFactory payloadFactory;
    private final KiroUpstreamClient kiroUpstreamClient;
    private final OpenAiUpstreamClient openAiUpstreamClient;
    private final OpenAiRequestAdapter openAiRequestAdapter;
    private final AnthropicUpstreamClient anthropicUpstreamClient;
    private final ProxyRouteResolver routes;
    private final Supplier<PluginVendorRouting> pluginVendors;

    UpstreamDispatcher(
        KiroPayloadFactory payloadFactory,
        KiroUpstreamClient kiroUpstreamClient,
        OpenAiUpstreamClient openAiUpstreamClient,
        OpenAiRequestAdapter openAiRequestAdapter,
        AnthropicUpstreamClient anthropicUpstreamClient,
        ProxyRouteResolver routes,
        Supplier<PluginVendorRouting> pluginVendors
    ) {
        this.payloadFactory = payloadFactory;
        this.kiroUpstreamClient = kiroUpstreamClient;
        this.openAiUpstreamClient = openAiUpstreamClient;
        this.openAiRequestAdapter = openAiRequestAdapter;
        this.anthropicUpstreamClient = anthropicUpstreamClient;
        this.routes = routes;
        this.pluginVendors = pluginVendors;
    }

    Mono<PlatformCompletionResult> callWithAccount(
        UpstreamRoute route,
        ProxyAccountEntity account,
        JsonNode request,
        String mappedModel,
        String sessionHint
    ) {
        if (!belongTogether(account, mappedModel)) {
            return Mono.error(refusedToMeet());
        }
        if (route == UpstreamRoute.OPENAI) {
            return openAiUpstreamClient.complete(account, request, openAiDispatchModel(account, mappedModel));
        }
        if (route == UpstreamRoute.ANTHROPIC && AccountPlatforms.isAnthropicApiKey(account)) {
            return anthropicUpstreamClient.complete(account, request, mappedModel);
        }
        String kiroModel = route == UpstreamRoute.ANTHROPIC ? stripAnthropicPrefix(mappedModel) : mappedModel;
        ObjectNode payload = payloadFactory.fromOpenAiChat(request, account, kiroModel, "AI_EDITOR", sessionHint);
        return kiroUpstreamClient.complete(account, payload, kiroModel);
    }

    Mono<PlatformCompletionResult> callResponsesWithAccount(
        UpstreamRoute route,
        ProxyAccountEntity account,
        JsonNode request,
        String mappedModel,
        String sessionHint
    ) {
        if (!belongTogether(account, mappedModel)) {
            return Mono.error(refusedToMeet());
        }
        if (route == UpstreamRoute.OPENAI) {
            if (AccountPlatforms.isPluginBound(account)) {
                // A plugin answers Chat Completions only. The Responses output is rendered from the result here, as it is for Kiro.
                return openAiUpstreamClient.complete(account, openAiRequestAdapter.responsesToChat(request), mappedModel);
            }
            return openAiUpstreamClient.completeResponses(account, request, openAiDispatchModel(account, mappedModel));
        }
        ObjectNode chat = openAiRequestAdapter.responsesToChat(request);
        if (route == UpstreamRoute.ANTHROPIC && AccountPlatforms.isAnthropicApiKey(account)) {
            return anthropicUpstreamClient.complete(account, chat, mappedModel);
        }
        String kiroModel = route == UpstreamRoute.ANTHROPIC ? stripAnthropicPrefix(mappedModel) : mappedModel;
        ObjectNode payload = payloadFactory.fromOpenAiChat(chat, account, kiroModel, "AI_EDITOR", sessionHint);
        return kiroUpstreamClient.complete(account, payload, kiroModel);
    }

    /**
     * Whether {@code account} and {@code model} may meet: an account a plugin serves is sent the models of a plugin and no
     * others, and the models of a plugin go to accounts a plugin serves and no others. Whatever routed them to each other (a
     * route chosen before the account cache was loaded, a tier, a fault elsewhere), the request is not sent when they do not.
     */
    boolean belongTogether(ProxyAccountEntity account, String model) {
        PluginVendorRouting routing = pluginVendors.get();
        boolean pluginModel = routing != null && routing.vendorOf(model).isPresent();
        return AccountPlatforms.isPluginBound(account) == pluginModel;
    }

    /** What a request fails with when it was about to be sent to an account that does not belong with its model: it was not sent, and the plugin is unavailable. */
    static EgressException refusedToMeet() {
        return EgressException.notSent(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE, null);
    }

    String openAiDispatchModel(ProxyAccountEntity account, String mappedModel) {
        if (AccountPlatforms.isPluginBound(account) || mappedModel == null) {
            return mappedModel;
        }
        String normalized = ProxyRequestShaper.routeModel(mappedModel);
        if (normalized.startsWith("openai-compatible/")) {
            return mappedModel;
        }
        return routes.catalogSpec(normalized)
            .filter(spec -> ModelCatalogProvider.ADMIN_OWNER.equals(spec.ownedBy()))
            .map(ModelDtos.ModelSpec::targetModelId)
            .filter(target -> target != null && !target.isBlank())
            .map(String::trim)
            .filter(target -> !target.equals(mappedModel.trim()))
            .orElse(mappedModel);
    }

    static String stripAnthropicPrefix(String model) {
        if (model == null) {
            return null;
        }
        String trimmed = model.trim();
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("anthropic/")) {
            return trimmed.substring("anthropic/".length());
        }
        if (normalized.startsWith("anthropic-compatible/")) {
            return trimmed.substring("anthropic-compatible/".length());
        }
        return trimmed;
    }
}
