package tech.starryapi.apikey;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.starryapi.config.JacksonConfig;
import tech.starryapi.platform.catalog.PlatformModelCatalogSupport;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

final class ApiKeyMapper {

    /**
     * Unmatchable sentinel returned when a non-empty {@code allowed_models} column cannot be parsed, ensuring
     * fail-closed enforcement rather than silently opening access to all models.
     */
    static final String CORRUPT_ALLOWLIST_SENTINEL = "\u0000CORRUPT_ALLOWED_MODELS";

    private static final Logger log = LoggerFactory.getLogger(ApiKeyMapper.class);
    private static final ObjectMapper JSON = JacksonConfig.newMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private ApiKeyMapper() {
    }

    static ApiKeyDtos.ApiKeyResponse toResponse(ApiKeyEntity entity) {
        String modelProvider = PlatformModelCatalogSupport.canonicalCatalogProvider(entity.getModelProvider());
        if (modelProvider == null || modelProvider.isBlank()) {
            modelProvider = entity.getModelProvider();
        }
        List<String> allowedModels = parseAllowedModels(entity.getAllowedModels());
        List<String> publicAllowed = allowedModels.equals(List.of(CORRUPT_ALLOWLIST_SENTINEL))
            ? List.of()
            : allowedModels;
        return new ApiKeyDtos.ApiKeyResponse(
            entity.getKeyId(),
            entity.getUserId(),
            entity.getName(),
            entity.getKeyValue(),
            entity.getKeyPrefix(),
            entity.getEnabled(),
            entity.getCreditsLimit(),
            modelProvider,
            entity.getBillingSource(),
            entity.getTotalRequests(),
            entity.getTotalCredits(),
            entity.getTotalInputTokens(),
            entity.getTotalOutputTokens(),
            entity.getLastUsedAt(),
            entity.getCreatedAt(),
            entity.getUpdatedAt(),
            // Left out for the key that has none, so a deployment that never used the preference lists its keys as before.
            tierPreference(entity.getTierPreference()),
            publicAllowed.isEmpty() ? null : publicAllowed
        );
    }

    /** The preference as the responses give it: left out for a key that has none. */
    static String tierPreference(String stored) {
        return stored == null || stored.isBlank() || "auto".equals(stored) ? null : stored;
    }

    /**
     * Parses the stored JSON array column into an immutable, deduplicated list (empty when unrestricted).
     * Fails closed with {@link #CORRUPT_ALLOWLIST_SENTINEL} if a non-blank value cannot be decoded.
     */
    static List<String> parseAllowedModels(String stored) {
        if (stored == null || stored.isBlank()) {
            return List.of();
        }
        try {
            List<String> raw = JSON.readValue(stored, STRING_LIST);
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            LinkedHashSet<String> cleaned = new LinkedHashSet<>();
            for (String item : raw) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.trim());
                }
            }
            return cleaned.isEmpty() ? List.of(CORRUPT_ALLOWLIST_SENTINEL) : List.copyOf(new ArrayList<>(cleaned));
        } catch (JacksonException error) {
            log.error("Failed to parse api_keys.allowed_models JSON; failing closed", error);
            return List.of(CORRUPT_ALLOWLIST_SENTINEL);
        }
    }

    /** Encodes a normalized allowlist into a JSON array string, or null when unrestricted. */
    static String serializeAllowedModels(List<String> models) {
        if (models == null || models.isEmpty()) {
            return null;
        }
        return JSON.writeValueAsString(models);
    }
}
