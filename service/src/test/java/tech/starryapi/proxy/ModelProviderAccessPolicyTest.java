package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tech.starryapi.apikey.ApiKeyPrincipal;
import tech.starryapi.common.ApiException;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;

class ModelProviderAccessPolicyTest {

    private final DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();

    @Test
    void restrictsCallsAndListingToAllowedModelsWithinProvider() {
        ApiKeyPrincipal principal = new ApiKeyPrincipal(
            "key-1", "u-1", "USER", "Pinned Claude Key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "Anthropic", false, "BALANCE", "auto", List.of("claude-sonnet-4.5")
        );

        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, principal, "claude-sonnet-4.5", "claude-sonnet-4.5"))
            .doesNotThrowAnyException();
        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, principal, "starry/claude-sonnet-4.5", "claude-sonnet-4.5"))
            .doesNotThrowAnyException();
        // Internal mapping to another model in the same provider still passes when requested model is allowed.
        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, principal, "claude-sonnet-4.5", "claude-haiku-4.5"))
            .doesNotThrowAnyException();

        // Non-OpenAI -fast suffix is never stripped into a different model.
        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, principal, "starry/claude-sonnet-4.5-fast", "claude-sonnet-4.5"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.getCode()).isEqualTo("MODEL_NOT_AVAILABLE");
            });

        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, principal, "claude-opus-4.5", "claude-opus-4.5"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_FORBIDDEN");
            });

        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, principal, "gpt-5.4", "gpt-5.4"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_PROVIDER_FORBIDDEN");
            });

        ModelDtos.ModelListResponse filtered = ModelProviderAccessPolicy.filterModelList(principal, catalog.modelList(0L));
        assertThat(filtered.data()).extracting(ModelDtos.ModelListItem::id).containsExactly("claude-sonnet-4.5");
    }

    @Test
    void openAiFastAliasAndSameProviderPrefixAreScopedStrictlyWithoutCrossProviderOrFastBypass() {
        ApiKeyPrincipal openAiPinned = new ApiKeyPrincipal(
            "key-oa", "u-1", "USER", "Pinned OpenAI Key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "OpenAI", false, "BALANCE", "auto", List.of("gpt-5.4")
        );

        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "gpt-5.4", "gpt-5.4"))
            .doesNotThrowAnyException();
        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "openai/gpt-5.4", "gpt-5.4"))
            .doesNotThrowAnyException();
        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "gpt-5.4-fast", "gpt-5.4"))
            .doesNotThrowAnyException();
        assertThatCode(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "starry/gpt-5.4-fast", "gpt-5.4"))
            .doesNotThrowAnyException();

        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "gpt-4o", "gpt-4o"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_FORBIDDEN");
            });
        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, openAiPinned, "anthropic/gpt-5.4", "gpt-5.4"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.getCode()).isEqualTo("MODEL_NOT_AVAILABLE");
            });

        // When a -fast model is its own independent catalog entry, allowing the base model must NOT unlock -fast.
        List<ModelDtos.ModelSpec> customSpecs = List.of(
            spec("acme-model", "Acme"),
            spec("acme-model-fast", "Acme"),
            spec("gpt-5", "OpenAI"),
            spec("gpt-5-fast", "OpenAI")
        );
        ModelCatalogProvider customCatalog = new ModelCatalogProvider() {
            @Override
            public List<ModelDtos.ModelSpec> models() {
                return customSpecs;
            }

            @Override
            public java.util.Optional<String> targetFor(String modelId) {
                return java.util.Optional.ofNullable(modelId);
            }
        };
        ApiKeyPrincipal acmePinned = new ApiKeyPrincipal(
            "key-acme", "u-1", "USER", "Acme Base Only", null, BigDecimal.ZERO, BigDecimal.TEN,
            "Acme", false, "BALANCE", "auto", List.of("acme-model")
        );
        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(customCatalog, acmePinned, "acme-model-fast", "acme-model-fast"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_FORBIDDEN");
            });

        ApiKeyPrincipal gpt5Pinned = new ApiKeyPrincipal(
            "key-gpt5", "u-1", "USER", "GPT-5 Base Only", null, BigDecimal.ZERO, BigDecimal.TEN,
            "OpenAI", false, "BALANCE", "auto", List.of("gpt-5")
        );
        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(customCatalog, gpt5Pinned, "gpt-5-fast", "gpt-5-fast"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_FORBIDDEN");
            });
    }

    @Test
    void allowsAllModelsOfProviderWhenAllowedModelsListIsEmpty() {
        ApiKeyPrincipal principal = new ApiKeyPrincipal(
            "key-2", "u-1", "USER", "OpenAI Key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "OpenAI", false, "BALANCE", "auto", List.of()
        );

        ModelDtos.ModelListResponse filtered = ModelProviderAccessPolicy.filterModelList(principal, catalog.modelList(0L));
        assertThat(filtered.data()).isNotEmpty();
        assertThat(filtered.data()).allSatisfy(item -> assertThat(item.provider()).isEqualTo("OpenAI"));
        assertThat(filtered.data()).extracting(ModelDtos.ModelListItem::id).contains("gpt-5.4", "gpt-5.3-codex");
    }

    private static ModelDtos.ModelSpec spec(String id, String provider) {
        return new ModelDtos.ModelSpec(
            id, id, provider, provider, "starry", id, ModelCatalogProvider.TEXT_ONLY, 128_000, 16_384, id
        );
    }
}
