package tech.starryapi.proxy;

import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import tech.starryapi.common.ApiException;
import tech.starryapi.common.JsonNodes;
import tech.starryapi.proxy.tier.RequestBounds;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Shapes a client request into the body the chosen upstream is sent, and reads the names and flags that decide that
 * shape. The facade keeps orchestration; these helpers own the protocol conversion the architecture notes said should
 * not accumulate on {@link ProxyFacade}.
 */
final class ProxyRequestShaper {

    private ProxyRequestShaper() {
    }

    static String routeModel(String model) {
        String normalized = model == null ? "" : model.trim().toLowerCase();
        return normalized.startsWith("starry/") ? normalized.substring("starry/".length()) : normalized;
    }

    static String stripStarryPrefix(String model) {
        if (model == null) {
            return null;
        }
        String trimmed = model.trim();
        return trimmed.toLowerCase(Locale.ROOT).startsWith("starry/") ? trimmed.substring("starry/".length()) : trimmed;
    }

    static String stripFastSuffix(String model) {
        if (model == null) {
            return null;
        }
        return model.toLowerCase(Locale.ROOT).endsWith("-fast") ? model.substring(0, model.length() - "-fast".length()) : model;
    }

    static boolean isPriorityTier(String tier) {
        if (tier == null || tier.isBlank()) {
            return false;
        }
        String normalized = tier.trim().toLowerCase(Locale.ROOT);
        return "priority".equals(normalized) || "fast".equals(normalized);
    }

    static boolean isFastOpenAiModel(String model) {
        String normalized = routeModel(model);
        if (normalized.startsWith("openai/")) {
            normalized = normalized.substring("openai/".length());
        }
        return normalized.endsWith("-fast")
            && (normalized.startsWith("gpt") || normalized.startsWith("chatgpt") || normalized.matches("o\\d.*"));
    }

    static boolean isFastRequested(JsonNode request, String requestedModel, String mappedModel) {
        return isPriorityTier(request.path("service_tier").asString(null))
            || isPriorityTier(request.path("serviceTier").asString(null))
            || request.path("fast").asBoolean(false)
            || request.path("fast_mode").asBoolean(false)
            || isFastOpenAiModel(requestedModel)
            || isFastOpenAiModel(mappedModel);
    }

    static String upstreamModelFor(String model, boolean requestedFastMode) {
        String normalized = stripStarryPrefix(model);
        return requestedFastMode && isFastOpenAiModel(normalized) ? stripFastSuffix(normalized) : normalized;
    }

    /** The Chat, Messages and Gemini entries: a request that names no output limit is held to {@link RequestBounds#FALLBACK_OUTPUT_TOKENS}. */
    static JsonNode boundedBillingRequest(JsonNode request, boolean responses) {
        return boundedBillingRequest(request, responses, RequestBounds.FALLBACK_OUTPUT_TOKENS);
    }

    /**
     * The request with the output limit it is reserved and sent upstream by: the largest the client wrote in any of the
     * fields, or {@code defaultLimit} when it wrote none. The reservation and the body the native sources are sent are read
     * from this one number; a relay is sent the number of its own mapping instead ({@code XpEligibility}).
     */
    static JsonNode boundedBillingRequest(JsonNode request, boolean responses, long defaultLimit) {
        // Only top-level token limits change here, so share the (possibly multi-MB) children instead of deep-copying them.
        ObjectNode bounded = JsonNodes.shallowCopy((ObjectNode) request);
        long limit = 0;
        for (String field : List.of("max_tokens", "max_completion_tokens", "max_output_tokens")) {
            JsonNode value = request.get(field);
            if (value == null) {
                continue;
            }
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0
                || value.longValue() > RequestBounds.MAX_OUTPUT_TOKENS) {
                throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "MAX_OUTPUT_TOKENS_INVALID",
                    "Maximum output tokens must be an integer between 1 and 1000000"
                );
            }
            limit = Math.max(limit, value.longValue());
        }
        if (limit == 0) {
            limit = defaultLimit;
        }
        bounded.put(responses ? "max_output_tokens" : bounded.has("max_completion_tokens") ? "max_completion_tokens" : "max_tokens", limit);
        return bounded;
    }

    static JsonNode openAiFastRequest(JsonNode request) {
        if (request instanceof ObjectNode object) {
            ObjectNode copy = JsonNodes.shallowCopy(object);
            copy.put("service_tier", "priority");
            copy.remove("serviceTier");
            copy.remove("fast");
            copy.remove("fast_mode");
            return copy;
        }
        return request;
    }

    static JsonNode openAiChatFromAnthropicMessages(JsonNode request, boolean deepSeekRoute) {
        if (!(request instanceof ObjectNode object)) {
            return request;
        }
        ObjectNode copy = JsonNodes.shallowCopy(object);
        if (copy.has("stop_sequences")) {
            if (!copy.has("stop")) {
                copy.set("stop", copy.get("stop_sequences"));
            }
            copy.remove("stop_sequences");
        }
        copy.remove(List.of("top_k", "metadata"));
        if (copy.has("thinking")) {
            JsonNode thinking = copy.get("thinking");
            if (deepSeekRoute && thinking != null && thinking.isObject()) {
                String type = thinking.path("type").asString("").trim().toLowerCase(Locale.ROOT);
                ObjectNode normalizedThinking = copy.objectNode();
                normalizedThinking.put("type", "disabled".equals(type) ? "disabled" : "enabled");
                copy.set("thinking", normalizedThinking);
            } else {
                copy.remove("thinking");
            }
        }
        return copy;
    }

    static JsonNode deepSeekRequest(JsonNode request) {
        if (request instanceof ObjectNode object) {
            ObjectNode copy = JsonNodes.shallowCopy(object);
            copy.remove(List.of("service_tier", "serviceTier", "fast", "fast_mode"));
            return copy;
        }
        return request;
    }
}
