package tech.starryapi.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tech.starryapi.common.ApiException;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.proxy.ModelProviderAccessPolicy;

/** What the key list tells about the source pool a key prefers: only what the owner chose, so the list reads as it did. */
class ApiKeyMapperTest {

    private static ApiKeyEntity key(String tierPreference) {
        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setKeyId("key-1");
        entity.setModelProvider("Anthropic");
        entity.setTierPreference(tierPreference);
        return entity;
    }

    @Test
    void aKeyThatPrefersAPoolSaysWhich() {
        assertThat(ApiKeyMapper.toResponse(key("kiro+")).tierPreference()).isEqualTo("kiro+");
        assertThat(ApiKeyMapper.toResponse(key("l2")).tierPreference()).isEqualTo("l2");
    }

    @Test
    void aKeyThatLeavesTheChoiceToTheGatewaySaysNothing() {
        assertThat(ApiKeyMapper.toResponse(key("auto")).tierPreference()).isNull();
        assertThat(ApiKeyMapper.toResponse(key(null)).tierPreference()).isNull();
        assertThat(ApiKeyMapper.toResponse(key(" ")).tierPreference()).isNull();
        assertThat(ApiKeyMapper.toResponse(new ApiKeyEntity()).tierPreference()).isNull();
    }

    @Test
    void parsesValidAllowedModelsAndFailsClosedOnCorruptJson() {
        assertThat(ApiKeyMapper.parseAllowedModels(null)).isEmpty();
        assertThat(ApiKeyMapper.parseAllowedModels("  ")).isEmpty();
        assertThat(ApiKeyMapper.parseAllowedModels("[]")).isEmpty();
        assertThat(ApiKeyMapper.parseAllowedModels("[\"gpt-5.4\", \" gpt-5.3-codex \", \"gpt-5.4\"]"))
            .containsExactly("gpt-5.4", "gpt-5.3-codex");

        List<String> corrupt = ApiKeyMapper.parseAllowedModels("{not-json");
        assertThat(corrupt).containsExactly(ApiKeyMapper.CORRUPT_ALLOWLIST_SENTINEL);
        assertThat(ApiKeyMapper.parseAllowedModels("[\"   \"]"))
            .containsExactly(ApiKeyMapper.CORRUPT_ALLOWLIST_SENTINEL);

        // Corrupt allowlist fails closed for both /v1/models and proxy calls instead of opening all models.
        DefaultModelCatalogProvider catalog = new DefaultModelCatalogProvider();
        ApiKeyPrincipal corruptPrincipal = new ApiKeyPrincipal(
            "key-corrupt", "u-1", "USER", "Corrupt Key", null, BigDecimal.ZERO, BigDecimal.TEN,
            "OpenAI", false, "BALANCE", "auto", corrupt
        );
        assertThat(ModelProviderAccessPolicy.filterModelList(corruptPrincipal, catalog.modelList(0L)).data()).isEmpty();
        assertThatThrownBy(() -> ModelProviderAccessPolicy.verify(catalog, corruptPrincipal, "gpt-5.4", "gpt-5.4"))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(ex.getCode()).isEqualTo("API_KEY_MODEL_FORBIDDEN");
            });

        // Response DTO does not leak the internal sentinel string.
        ApiKeyEntity entity = key("auto");
        entity.setAllowedModels("{not-json");
        assertThat(ApiKeyMapper.toResponse(entity).allowedModels()).isNull();
    }
}
