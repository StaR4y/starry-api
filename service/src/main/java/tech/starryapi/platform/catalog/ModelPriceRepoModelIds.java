package tech.starryapi.platform.catalog;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.core.io.ClassPathResource;
import tech.starryapi.config.JacksonConfig;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos.ModelSpec;
import tech.starryapi.platform.catalog.PlatformModelCatalogSupport.AliasProfile;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

public final class ModelPriceRepoModelIds {

    public static final String SOURCE_URL =
        "https://github.com/Wei-Shaw/model-price-repo";
    public static final String BUNDLED_CATALOG =
        "model-pricing/model_prices_and_context_window.json";

    private static final Set<String> OPENAI_PROVIDERS = Set.of("openai");
    private static final Set<String> ANTHROPIC_PROVIDERS = Set.of("anthropic");
    private static final Set<String> GOOGLE_PROVIDERS = Set.of(
        "gemini",
        "vertex_ai",
        "vertex_ai-language-models"
    );
    private static final Set<String> DEEPSEEK_PROVIDERS = Set.of("deepseek");
    private static final Set<String> SUPPORTED_MODES = Set.of("chat", "responses");
    private static final Set<String> SUPPORTED_ENDPOINTS = Set.of(
        "/v1/chat/completions",
        "/v1/responses",
        "/v1/messages",
        "/v1/completions"
    );
    private static final List<String> KNOWN_UPSTREAM_PREFIXES = List.of(
        "openai/",
        "anthropic/",
        "gemini/",
        "vertex_ai/",
        "google/",
        "deepseek/"
    );

    public static final List<String> OPENAI;
    public static final List<String> ANTHROPIC;
    public static final List<String> GOOGLE;
    public static final List<String> DEEPSEEK;

    static {
        JsonNode catalog = loadCatalog();
        OPENAI = List.copyOf(collectEntries(catalog, OPENAI_PROVIDERS, "openai").keySet());
        ANTHROPIC = List.copyOf(collectEntries(catalog, ANTHROPIC_PROVIDERS, "anthropic").keySet());
        GOOGLE = List.copyOf(collectEntries(catalog, GOOGLE_PROVIDERS, "google").keySet());
        DEEPSEEK = List.copyOf(collectEntries(catalog, DEEPSEEK_PROVIDERS, null).keySet());
    }

    private static final AliasProfile OPENAI_PROFILE = new AliasProfile(
        "OpenAI",
        ModelCatalogProvider.STARRY_OWNER,
        "OpenAI model from model-price-repo",
        ModelCatalogProvider.TEXT_AND_IMAGE,
        ModelCatalogProvider.DEFAULT_INPUT_TOKENS,
        ModelCatalogProvider.DEFAULT_OUTPUT_TOKENS
    );
    private static final AliasProfile ANTHROPIC_PROFILE = new AliasProfile(
        "Anthropic",
        ModelCatalogProvider.STARRY_OWNER,
        "Anthropic model from model-price-repo",
        ModelCatalogProvider.TEXT_AND_IMAGE,
        ModelCatalogProvider.DEFAULT_INPUT_TOKENS,
        ModelCatalogProvider.DEFAULT_OUTPUT_TOKENS
    );
    private static final AliasProfile GOOGLE_PROFILE = new AliasProfile(
        "Google",
        ModelCatalogProvider.STARRY_OWNER,
        "Google model from model-price-repo",
        ModelCatalogProvider.TEXT_AND_IMAGE,
        ModelCatalogProvider.DEFAULT_INPUT_TOKENS,
        ModelCatalogProvider.DEFAULT_OUTPUT_TOKENS
    );
    private static final AliasProfile DEEPSEEK_PROFILE = new AliasProfile(
        "DeepSeek",
        ModelCatalogProvider.STARRY_OWNER,
        "DeepSeek model from model-price-repo",
        ModelCatalogProvider.TEXT_ONLY,
        ModelCatalogProvider.DEFAULT_INPUT_TOKENS,
        ModelCatalogProvider.DEFAULT_OUTPUT_TOKENS
    );

    private ModelPriceRepoModelIds() {
    }

    public static List<ModelSpec> syncedSpecs(JsonNode catalog) {
        if (catalog == null || !catalog.isObject()) {
            return List.of();
        }
        List<ModelSpec> models = new ArrayList<>();
        models.addAll(specsFor(catalog, OPENAI_PROVIDERS, "openai", OPENAI_PROFILE, false, false));
        models.addAll(specsFor(catalog, ANTHROPIC_PROVIDERS, "anthropic", ANTHROPIC_PROFILE, true, false));
        models.addAll(specsFor(catalog, GOOGLE_PROVIDERS, "google", GOOGLE_PROFILE, false, false));
        models.addAll(specsFor(catalog, DEEPSEEK_PROVIDERS, null, DEEPSEEK_PROFILE, false, true));
        return List.copyOf(models);
    }

    private static List<ModelSpec> specsFor(
        JsonNode catalog,
        Set<String> providers,
        String providerPrefix,
        AliasProfile baseProfile,
        boolean anthropic,
        boolean deepseek
    ) {
        Map<String, CatalogEntry> entries = collectEntries(catalog, providers, providerPrefix);
        Map<String, ModelSpec> specsById = new LinkedHashMap<>();
        for (CatalogEntry entry : entries.values()) {
            int maxInput = entry.maxInputTokens() > 0 ? entry.maxInputTokens() : baseProfile.maxInputTokens();
            int maxOutput = entry.maxOutputTokens() > 0 ? entry.maxOutputTokens() : baseProfile.maxOutputTokens();
            String requestFormat = entry.responsesOnly() ? "OPENAI_RESPONSES" : "OPENAI_CHAT_COMPLETIONS";
            String endpoint = entry.responsesOnly() ? "/v1/responses" : "/v1/chat/completions";
            for (String aliasId : aliasIdsFor(entry.prefixedId(), providerPrefix)) {
                String key = aliasId.toLowerCase(Locale.ROOT);
                if (specsById.containsKey(key)) {
                    continue;
                }
                String local = PlatformModelCatalogSupport.localModelId(aliasId);
                String target = deepseek ? local : routedTarget(aliasId, anthropic);
                specsById.put(key, new ModelSpec(
                    aliasId,
                    local + " compatible alias",
                    baseProfile.provider(),
                    familyOf(aliasId),
                    baseProfile.owner(),
                    baseProfile.description(),
                    baseProfile.supportedInputTypes(),
                    maxInput,
                    maxOutput,
                    target,
                    null,
                    requestFormat,
                    endpoint
                ));
            }
        }
        return List.copyOf(specsById.values());
    }

    private static List<String> aliasIdsFor(String id, String providerPrefix) {
        String local = PlatformModelCatalogSupport.localModelId(id);
        if (providerPrefix == null || providerPrefix.isBlank() || id.equals(local)) {
            return List.of(local);
        }
        return List.of(local, id);
    }

    private static Map<String, CatalogEntry> collectEntries(
        JsonNode catalog,
        Set<String> providers,
        String providerPrefix
    ) {
        TreeMap<String, CatalogEntry> entries = new TreeMap<>();
        catalog.properties().forEach(entry -> {
            JsonNode metadata = entry.getValue();
            if (metadata == null || !metadata.isObject()) {
                return;
            }
            String provider = metadata.path("litellm_provider").asString("")
                .trim()
                .toLowerCase(Locale.ROOT);
            String mode = metadata.path("mode").asString("chat").trim().toLowerCase(Locale.ROOT);
            if (providers.contains(provider)
                && SUPPORTED_MODES.contains(mode)
                && hasTokenPrices(metadata)
                && supportsTextEndpoint(metadata)
                && isAllowedForProvider(provider, entry.getKey())) {
                String id = providerId(entry.getKey(), providerPrefix);
                if (id.isEmpty()) {
                    return;
                }
                int maxInput = positiveInt(metadata.get("max_input_tokens"));
                if (maxInput <= 0) {
                    maxInput = positiveInt(metadata.get("max_tokens"));
                }
                int maxOutput = positiveInt(metadata.get("max_output_tokens"));
                boolean responsesOnly = isResponsesOnly(mode, metadata);
                entries.merge(id, new CatalogEntry(id, maxInput, maxOutput, responsesOnly),
                    (left, right) -> new CatalogEntry(
                        left.prefixedId(),
                        Math.max(left.maxInputTokens(), right.maxInputTokens()),
                        Math.max(left.maxOutputTokens(), right.maxOutputTokens()),
                        left.responsesOnly() && right.responsesOnly()
                    ));
            }
        });
        return entries;
    }

    private static boolean hasTokenPrices(JsonNode metadata) {
        return nonNegativeDecimal(metadata.get("input_cost_per_token")) != null
            && nonNegativeDecimal(metadata.get("output_cost_per_token")) != null;
    }

    private static boolean supportsTextEndpoint(JsonNode metadata) {
        JsonNode endpoints = metadata.get("supported_endpoints");
        if (endpoints == null || !endpoints.isArray() || endpoints.isEmpty()) {
            return true;
        }
        for (JsonNode endpoint : endpoints) {
            if (SUPPORTED_ENDPOINTS.contains(endpoint.asString(""))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isResponsesOnly(String mode, JsonNode metadata) {
        JsonNode endpoints = metadata.get("supported_endpoints");
        if (endpoints != null && endpoints.isArray() && !endpoints.isEmpty()) {
            boolean hasResponses = false;
            boolean hasChat = false;
            for (JsonNode endpoint : endpoints) {
                String path = endpoint.asString("");
                if ("/v1/responses".equals(path)) {
                    hasResponses = true;
                } else if ("/v1/chat/completions".equals(path) || "/v1/messages".equals(path)) {
                    hasChat = true;
                }
            }
            if (hasResponses && !hasChat) {
                return true;
            }
        }
        return "responses".equals(mode);
    }

    private static int positiveInt(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt() && node.intValue() > 0
            ? node.intValue()
            : 0;
    }

    private static BigDecimal nonNegativeDecimal(JsonNode value) {
        if (value == null || !value.isNumber()) {
            return null;
        }
        BigDecimal decimal = value.decimalValue();
        return decimal.signum() >= 0 ? decimal : null;
    }

    private static String familyOf(String id) {
        String local = PlatformModelCatalogSupport.localModelId(id).toLowerCase(Locale.ROOT);
        if (local.contains("codex")) {
            return "Codex";
        }
        if (local.startsWith("gpt-6")) {
            return "GPT-6";
        }
        if (local.startsWith("gpt-5")) {
            return "GPT-5";
        }
        if (local.startsWith("gpt-4") || local.startsWith("chatgpt-4")) {
            return "GPT-4";
        }
        if (local.startsWith("gpt-3.5")) {
            return "GPT-3.5";
        }
        if (local.matches("o\\d.*")) {
            return "OpenAI Reasoning";
        }
        if (local.startsWith("gpt-oss")) {
            return "OpenAI OSS";
        }
        if (local.startsWith("gpt-") || local.startsWith("chatgpt-")) {
            return "GPT";
        }
        if (local.contains("sonnet") || local.contains("haiku") || local.contains("opus")
            || local.startsWith("claude-") || local.contains("fable-") || local.contains("mythos-")) {
            if (local.contains("claude-3") || local.contains("3.")) {
                return "Claude 3";
            }
            if (local.contains("claude-5")
                || local.contains("fable-5")
                || local.contains("mythos-5")
                || (local.contains("-5-") && !local.contains("4-5") && !local.contains("4.5"))
                || (local.endsWith("-5") && !local.contains("4-5") && !local.contains("4.5"))) {
                return "Claude 5";
            }
            return "Claude 4";
        }
        if (local.startsWith("gemini") || local.startsWith("gemma") || local.startsWith("lyria")) {
            return PlatformModelCatalogSupport.googleFamily(id);
        }
        if (local.startsWith("deepseek-v4")) {
            return "DeepSeek V4";
        }
        if (local.startsWith("deepseek")) {
            return "DeepSeek";
        }
        return "Other";
    }

    private static String routedTarget(String id, boolean anthropic) {
        String local = PlatformModelCatalogSupport.localModelId(id).toLowerCase(Locale.ROOT);
        if (anthropic) {
            if (local.contains("haiku")) {
                return ModelCatalogProvider.FAST_TARGET_MODEL_ID;
            }
            if (local.contains("opus") && !local.contains("3")) {
                return "claude-opus-4.5";
            }
            return ModelCatalogProvider.DEFAULT_TARGET_MODEL_ID;
        }
        if (local.contains("mini") || local.contains("nano") || local.contains("flash") || local.contains("lite")) {
            return ModelCatalogProvider.FAST_TARGET_MODEL_ID;
        }
        return ModelCatalogProvider.DEFAULT_TARGET_MODEL_ID;
    }

    private static String stripKnownPrefix(String modelId) {
        String normalized = modelId == null ? "" : modelId.trim().toLowerCase(Locale.ROOT);
        for (String prefix : KNOWN_UPSTREAM_PREFIXES) {
            if (normalized.startsWith(prefix)) {
                return normalized.substring(prefix.length());
            }
        }
        return normalized;
    }

    private static boolean isAllowedForProvider(String provider, String rawModelId) {
        if ("vertex_ai".equals(provider) || "vertex_ai-language-models".equals(provider)) {
            String local = stripKnownPrefix(rawModelId);
            return local.startsWith("gemini") || local.startsWith("gemma") || local.startsWith("lyria");
        }
        return true;
    }

    private static String providerId(String modelId, String providerPrefix) {
        String normalized = stripKnownPrefix(modelId);
        if (normalized.isEmpty()) {
            return "";
        }
        if (providerPrefix == null || providerPrefix.isBlank() || normalized.startsWith(providerPrefix + "/")) {
            return normalized;
        }
        return providerPrefix + "/" + normalized;
    }

    private static JsonNode loadCatalog() {
        try (InputStream input = new ClassPathResource(BUNDLED_CATALOG).getInputStream()) {
            JsonNode root = JacksonConfig.newMapper().readTree(input);
            if (root == null || !root.isObject()) {
                throw new IllegalStateException("Bundled model price catalog must be a JSON object");
            }
            return root;
        } catch (IOException | JacksonException error) {
            throw new IllegalStateException("Could not load bundled model price catalog", error);
        }
    }

    private record CatalogEntry(String prefixedId, int maxInputTokens, int maxOutputTokens, boolean responsesOnly) {
    }
}
