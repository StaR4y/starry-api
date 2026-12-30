package tech.starryapi.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import tech.starryapi.platform.catalog.ModelPriceRepoModelIds;
import tech.starryapi.model.OfficialModelPricingService.OfficialModelPrice;
import tech.starryapi.model.OfficialPriceResolver.OfficialPriceMatch;
import tools.jackson.databind.json.JsonMapper;

class OfficialModelPricingServiceTest {

    private final OfficialModelPricingService service = new OfficialModelPricingService(
        WebClient.builder().build(),
        JsonMapper.builder().build(),
        new OfficialModelPricingProperties()
    );

    @Test
    void loadsBundledCatalogAndResolvesProviderPrefixes() {
        OfficialModelPrice direct = service.find("gpt-5.5").orElseThrow();
        OfficialModelPrice prefixed = service.find("openai/gpt-5.5").orElseThrow();

        assertThat(service.size()).isGreaterThan(200);
        assertThat(direct.inputCostPerToken()).isEqualByComparingTo(new BigDecimal("0.000005"));
        assertThat(direct.outputCostPerToken()).isEqualByComparingTo(new BigDecimal("0.00003"));
        assertThat(prefixed).isEqualTo(direct);
    }

    @Test
    void listsTheMostOutputTokensTheCatalogGivesAModelAndNothingForAModelItDoesNotListOrListsWithNone() {
        // What the upstream of a model itself holds a request to, read under the same ids as the price (a dotted Claude id,
        // a chat alias), so that the default of a request that names no limit can be held to it.
        assertThat(service.maxOutputTokens("gpt-4o")).hasValue(16_384);
        assertThat(service.maxOutputTokens("chatgpt-4o")).hasValue(16_384);
        assertThat(service.maxOutputTokens("openai/gpt-4.1")).hasValue(32_768);
        assertThat(service.maxOutputTokens("gpt-4")).hasValue(4_096);
        assertThat(service.maxOutputTokens("gpt-5.4")).hasValue(128_000);
        assertThat(service.maxOutputTokens("claude-sonnet-4.5")).hasValue(64_000);
        assertThat(service.maxOutputTokens("claude-opus-4-6")).hasValue(128_000);
        assertThat(service.maxOutputTokens("gpt-5.3-codex")).hasValue(128_000);
        assertThat(service.maxOutputTokens("a-model-nobody-lists")).isEmpty();
        assertThat(service.maxOutputTokens(null)).isEmpty();
        assertThat(service.maxOutputTokens("gpt-4o-mini-tts")).as("a catalog entry with no output figure").isEmpty();
    }

    @Test
    void resolvesCatalogAliasesWithoutUsingRoutingTargets() {
        OfficialPriceMatch gpt = service.resolve("gpt-5.5", true).orElseThrow();
        OfficialPriceMatch sonnet = service.resolve("sonnet", true).orElseThrow();
        OfficialPriceMatch dotted = service.resolve("claude-sonnet-4.5", true).orElseThrow();
        OfficialPriceMatch alias = service.resolve("claude-4-sonnet", true).orElseThrow();

        assertThat(gpt.price()).isEqualTo(service.find("gpt-5.5").orElseThrow());
        assertThat(gpt.matchedId()).isEqualTo("gpt-5.5");
        assertThat(sonnet.price().inputCostPerToken()).isPositive();
        assertThat(sonnet.matchedId()).contains("sonnet");
        assertThat(dotted.matchedId()).isEqualTo("claude-sonnet-4-5");
        assertThat(alias.price().inputCostPerToken()).isPositive();
        assertThat(alias.matchedId()).contains("sonnet");
        assertThat(service.find("claude-sonnet-4.5")).isPresent();
        assertThat(service.find("chatgpt-4o")).isPresent();
        assertThat(service.resolve("gpt-6", true).orElseThrow().matchedId()).contains("gpt-6");
        assertThat(service.resolve("gemini-1.5-pro", true).orElseThrow().price().inputCostPerToken()).isPositive();
    }

    @Test
    void resolvesEveryDefaultModelIdSourcedFromTheBundledRepositoryCatalog() {
        List<String> defaultModelIds = java.util.stream.Stream.of(
            ModelPriceRepoModelIds.OPENAI,
            ModelPriceRepoModelIds.ANTHROPIC,
            ModelPriceRepoModelIds.GOOGLE,
            ModelPriceRepoModelIds.DEEPSEEK
        ).flatMap(List::stream).toList();

        assertThat(defaultModelIds).hasSizeGreaterThan(200)
            .contains("openai/gpt-5.3-codex", "google/gemini-3-pro-preview", "anthropic/claude-opus-4-8", "deepseek-v3.2")
            .allSatisfy(modelId ->
                assertThat(service.find(modelId))
                    .as("official price for %s", modelId)
                    .isPresent()
            );
    }

    @Test
    void requiresBothPricesAndPreservesExplicitZeroCosts() {
        byte[] json = ("""
            {
              "usable": {
                "input_cost_per_token": 0.000001,
                "output_cost_per_token": 0.000002,
                "cache_creation_input_token_cost": 0
              },
              "missing-output": {"input_cost_per_token": 0.000001},
              "free": {"input_cost_per_token": 0, "output_cost_per_token": 0},
              "invalid": {"input_cost_per_token": -1, "output_cost_per_token": 1}
            }
            """).getBytes(StandardCharsets.UTF_8);

        Map<String, OfficialModelPrice> parsed = service.parseCatalog(json);

        assertThat(parsed).containsOnlyKeys("usable", "free");
        assertThat(parsed.get("usable").cacheWriteCostPerToken()).isZero();
        assertThat(parsed.get("usable").cacheReadCostPerToken()).isEqualByComparingTo("0.000001");
        assertThat(parsed.get("free").inputCostPerToken()).isZero();
        assertThat(parsed.get("free").outputCostPerToken()).isZero();
    }

    @Test
    void refreshesOnlyWhenDownloadedCatalogMatchesChecksum() throws Exception {
        byte[] remoteCatalog = """
            {
              "remote-model": {
                "input_cost_per_token": 0.000003,
                "output_cost_per_token": 0.000009
              }
            }
            """.getBytes(StandardCharsets.UTF_8);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(remoteCatalog));
        OfficialModelPricingService refreshed = remoteService(remoteCatalog, checksum);

        refreshed.refresh().block();

        assertThat(refreshed.find("remote-model")).isPresent();
        assertThat(refreshed.find("gpt-5.5")).isEmpty();

        OfficialModelPricingService rejected = remoteService(remoteCatalog, "0".repeat(64));
        assertThatThrownBy(() -> rejected.refresh().block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("checksum does not match");
        assertThat(rejected.find("gpt-5.5")).isPresent();
        assertThat(rejected.find("remote-model")).isEmpty();
    }

    @Test
    void appendsOfficialGoogleChatIdsWhenCatalogSyncIsEnabled() throws Exception {
        byte[] remoteCatalog = """
            {
              "gemini-brand-new-sync": {
                "litellm_provider": "gemini",
                "mode": "chat",
                "input_cost_per_token": 0.000001,
                "output_cost_per_token": 0.000002,
                "supported_endpoints": ["/v1/chat/completions"]
              }
            }
            """.getBytes(StandardCharsets.UTF_8);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(remoteCatalog));
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
        OfficialModelPricingService disabled = remoteService(remoteCatalog, checksum, catalog, false);

        disabled.refresh().block();
        assertThat(catalog.models()).noneMatch(model -> "gemini-brand-new-sync".equals(model.id())
            || "google/gemini-brand-new-sync".equals(model.id()));

        OfficialModelPricingService enabled = remoteService(remoteCatalog, checksum, catalog, true);
        enabled.refresh().block();
        assertThat(catalog.models()).extracting(ModelDtos.ModelSpec::id)
            .contains("gemini-brand-new-sync", "google/gemini-brand-new-sync");
        assertThat(catalog.models())
            .filteredOn(model -> "google/gemini-brand-new-sync".equals(model.id()))
            .singleElement()
            .satisfies(model -> {
                assertThat(model.provider()).isEqualTo("Google");
                assertThat(model.family()).isEqualTo("Google");
            });
    }

    @Test
    void groupsNumberedGeminiFamiliesFromOfficialIds() {
        assertThat(tech.starryapi.platform.catalog.PlatformModelCatalogSupport.googleFamily("google/gemini-3.8-flash"))
            .isEqualTo("Gemini 3.8");
        assertThat(tech.starryapi.platform.catalog.PlatformModelCatalogSupport.googleFamily("gemini-3-flash"))
            .isEqualTo("Gemini 3");
        assertThat(tech.starryapi.platform.catalog.PlatformModelCatalogSupport.googleFamily("gemini-2.0-flash"))
            .isEqualTo("Gemini 2.0");
    }

    @Test
    void appliesAlreadyLoadedOfficialIdsWhenSyncIsTurnedOnWithoutRefresh() throws Exception {
        byte[] remoteCatalog = """
            {
              "gemini-brand-new-sync": {
                "litellm_provider": "gemini",
                "mode": "chat",
                "input_cost_per_token": 0.000001,
                "output_cost_per_token": 0.000002,
                "supported_endpoints": ["/v1/chat/completions"]
              }
            }
            """.getBytes(StandardCharsets.UTF_8);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(remoteCatalog));
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
        OfficialModelPricingService service = remoteService(remoteCatalog, checksum, catalog, false);

        service.refresh().block();
        assertThat(catalog.models()).noneMatch(model -> "google/gemini-brand-new-sync".equals(model.id()));

        service.updateSource(new ModelDtos.UpdateModelPricingSourceRequest(false, true, null, null, false))
            .block();

        assertThat(catalog.models()).extracting(ModelDtos.ModelSpec::id)
            .contains("google/gemini-brand-new-sync");
        assertThat(catalog.models())
            .filteredOn(model -> model.provider() != null && model.provider().equalsIgnoreCase("Gemini"))
            .isEmpty();
    }

    @Test
    void syncsResponsesCodexAndVertexAiModelsWithRealContextAndOutputWindowsAndFallsBackToMirror() throws Exception {
        byte[] remoteCatalog = """
            {
              "gpt-5.9-codex-test": {
                "litellm_provider": "openai",
                "mode": "responses",
                "max_input_tokens": 300000,
                "max_output_tokens": 128000,
                "input_cost_per_token": 0.000002,
                "output_cost_per_token": 0.000014,
                "supported_endpoints": ["/v1/responses"]
              },
              "gemini-4-vertex-test": {
                "litellm_provider": "vertex_ai",
                "mode": "chat",
                "max_input_tokens": 1048576,
                "max_output_tokens": 65535,
                "input_cost_per_token": 0.000001,
                "output_cost_per_token": 0.000004,
                "supported_endpoints": ["/v1/chat/completions"]
              }
            }
            """.getBytes(StandardCharsets.UTF_8);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(remoteCatalog));
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();

        OfficialModelPricingProperties properties = new OfficialModelPricingProperties();
        properties.setSourceUrl("https://primary.test/catalog.json");
        properties.setChecksumUrl("https://primary.test/catalog.sha256");
        properties.setFallbackSourceUrl("https://mirror.test/catalog.json");
        properties.setFallbackChecksumUrl("https://mirror.test/catalog.sha256");
        properties.setSyncCatalogIds(true);

        ExchangeFunction exchange = request -> {
            String url = request.url().toString();
            if (url.startsWith("https://primary.test/")) {
                return reactor.core.publisher.Mono.error(new RuntimeException("primary unreachable"));
            }
            String body = url.endsWith(".sha256") ? checksum : new String(remoteCatalog, StandardCharsets.UTF_8);
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).body(body).build());
        };
        OfficialModelPricingService withFallback = new OfficialModelPricingService(
            WebClient.builder().exchangeFunction(exchange).build(),
            JsonMapper.builder().build(),
            properties,
            null,
            catalog
        );

        withFallback.refresh().block();

        assertThat(catalog.models())
            .filteredOn(model -> "gpt-5.9-codex-test".equals(model.id()))
            .singleElement()
            .satisfies(model -> {
                assertThat(model.provider()).isEqualTo("OpenAI");
                assertThat(model.family()).isEqualTo("Codex");
                assertThat(model.maxInputTokens()).isEqualTo(300_000);
                assertThat(model.maxOutputTokens()).isEqualTo(128_000);
                assertThat(model.endpoint()).isEqualTo("/v1/responses");
                assertThat(model.requestFormat()).isEqualTo("OPENAI_RESPONSES");
            });
        assertThat(catalog.models())
            .filteredOn(model -> "google/gemini-4-vertex-test".equals(model.id()))
            .singleElement()
            .satisfies(model -> {
                assertThat(model.provider()).isEqualTo("Google");
                assertThat(model.maxInputTokens()).isEqualTo(1_048_576);
                assertThat(model.maxOutputTokens()).isEqualTo(65_535);
            });
    }

    @Test
    void mergesSyncedContextWindowsAndResponsesEndpointIntoExistingBuiltInModels() {
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
        OfficialModelPricingProperties properties = new OfficialModelPricingProperties();
        properties.setSyncCatalogIds(true);

        new OfficialModelPricingService(
            WebClient.builder().build(),
            JsonMapper.builder().build(),
            properties,
            null,
            catalog
        );

        assertThat(catalog.models())
            .filteredOn(model -> "gpt-5.3-codex".equals(model.id()))
            .singleElement()
            .satisfies(model -> {
                assertThat(model.maxInputTokens()).isGreaterThan(200_000);
                assertThat(model.maxOutputTokens()).isEqualTo(128_000);
                assertThat(model.requestFormat()).isEqualTo("OPENAI_RESPONSES");
                assertThat(model.endpoint()).isEqualTo("/v1/responses");
            });
        assertThat(catalog.models())
            .filteredOn(model -> "gpt-5.4".equals(model.id()))
            .singleElement()
            .satisfies(model -> {
                assertThat(model.maxInputTokens()).isGreaterThan(200_000);
                assertThat(model.maxOutputTokens()).isEqualTo(128_000);
            });
    }

    @Test
    void doesNotFallBackToDefaultMirrorWhenChecksumUrlIsCustomizedAndReportsEmptyUpstreamBody() {
        OfficialModelPricingProperties properties = new OfficialModelPricingProperties();
        properties.setChecksumUrl("https://custom-checksum.test/model.sha256");

        java.util.List<String> requestedUrls = new java.util.ArrayList<>();
        ExchangeFunction exchange = request -> {
            requestedUrls.add(request.url().toString());
            if (request.url().toString().contains("custom-checksum.test")) {
                return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).build());
            }
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).body("{}").build());
        };
        OfficialModelPricingService pricingService = new OfficialModelPricingService(
            WebClient.builder().exchangeFunction(exchange).build(),
            JsonMapper.builder().build(),
            properties
        );

        assertThatThrownBy(() -> pricingService.refresh().block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Empty response from official model price");
        assertThat(requestedUrls).noneMatch(url -> url.contains("jsdelivr"));
    }

    @Test
    void classifiesClaude45AndClaude5CorrectlyAndFiltersNonGoogleVertexModels() throws Exception {
        byte[] remoteCatalog = """
            {
              "claude-sonnet-4-5-20250929": {
                "litellm_provider": "anthropic",
                "mode": "chat",
                "input_cost_per_token": 0.000003,
                "output_cost_per_token": 0.000015
              },
              "claude-opus-5-6": {
                "litellm_provider": "anthropic",
                "mode": "chat",
                "input_cost_per_token": 0.000005,
                "output_cost_per_token": 0.000025
              },
              "vertex_ai/claude-3-5-sonnet": {
                "litellm_provider": "vertex_ai",
                "mode": "chat",
                "input_cost_per_token": 0.000003,
                "output_cost_per_token": 0.000015
              },
              "vertex_ai/gemini-4-pro-test": {
                "litellm_provider": "vertex_ai",
                "mode": "chat",
                "input_cost_per_token": 0.000001,
                "output_cost_per_token": 0.000004
              }
            }
            """.getBytes(StandardCharsets.UTF_8);

        List<ModelDtos.ModelSpec> specs = ModelPriceRepoModelIds.syncedSpecs(JsonMapper.builder().build().readTree(remoteCatalog));

        assertThat(specs)
            .filteredOn(spec -> "claude-sonnet-4-5-20250929".equals(spec.id()))
            .singleElement()
            .extracting(ModelDtos.ModelSpec::family)
            .isEqualTo("Claude 4");
        assertThat(specs)
            .filteredOn(spec -> "claude-opus-5-6".equals(spec.id()))
            .singleElement()
            .extracting(ModelDtos.ModelSpec::family)
            .isEqualTo("Claude 5");
        assertThat(specs)
            .extracting(ModelDtos.ModelSpec::id)
            .contains("google/gemini-4-pro-test", "gemini-4-pro-test")
            .doesNotContain("google/vertex_ai/gemini-4-pro-test", "google/claude-3-5-sonnet", "google/vertex_ai/claude-3-5-sonnet");
    }

    private OfficialModelPricingService remoteService(byte[] catalog, String checksum) {
        return remoteService(catalog, checksum, null, false);
    }

    private OfficialModelPricingService remoteService(
        byte[] catalog,
        String checksum,
        DefaultModelCatalogProvider catalogProvider,
        boolean syncCatalogIds
    ) {
        OfficialModelPricingProperties properties = new OfficialModelPricingProperties();
        properties.setSourceUrl("https://pricing.test/catalog.json");
        properties.setChecksumUrl("https://pricing.test/catalog.sha256");
        properties.setSyncCatalogIds(syncCatalogIds);
        ExchangeFunction exchange = request -> {
            boolean checksumRequest = request.url().toString().equals(properties.getChecksumUrl());
            String body = checksumRequest ? checksum : new String(catalog, StandardCharsets.UTF_8);
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).body(body).build());
        };
        return new OfficialModelPricingService(
            WebClient.builder().exchangeFunction(exchange).build(),
            JsonMapper.builder().build(),
            properties,
            null,
            catalogProvider
        );
    }
}
