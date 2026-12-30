package tech.starryapi.apikey;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class ApiKeyDtos {

    private ApiKeyDtos() {
    }

    /**
     * {@code tierPreference} is the source pool the key asks for when a request names none (design 6.1): {@code auto}
     * (the default), a pool identifier, {@code L<N>} or {@code <N>}, optionally followed by {@code +} for "that pool or
     * any below". {@code allowedModels} optionally restricts the key to specific model IDs within {@code modelProvider};
     * omitted or empty allows every enabled model of {@code modelProvider}.
     */
    public record CreateApiKeyRequest(
        @NotBlank @Size(max = 128) String name,
        @jakarta.validation.constraints.DecimalMin("0") @jakarta.validation.constraints.Digits(integer = 14, fraction = 6) BigDecimal creditsLimit,
        @NotBlank @Size(max = 64) String modelProvider,
        String billingSource,
        String tierPreference,
        List<String> allowedModels
    ) {
        public CreateApiKeyRequest(String name, BigDecimal creditsLimit, String modelProvider, String billingSource, String tierPreference) {
            this(name, creditsLimit, modelProvider, billingSource, tierPreference, null);
        }

        public CreateApiKeyRequest(String name, BigDecimal creditsLimit, String modelProvider, String billingSource) {
            this(name, creditsLimit, modelProvider, billingSource, null, null);
        }

        public CreateApiKeyRequest(String name, BigDecimal creditsLimit, String modelProvider) {
            this(name, creditsLimit, modelProvider, "BALANCE", null, null);
        }
    }

    /**
     * {@code tierPreference} as in {@link CreateApiKeyRequest}; omitted it leaves the preference as it is, {@code auto}
     * clears it. {@code allowedModels}: omitted leaves the current allowlist untouched (unless {@code modelProvider}
     * changes, which resets it); an empty list clears the restriction back to all models of the provider.
     */
    public record UpdateApiKeyRequest(
        @Size(min = 1, max = 128) String name,
        Boolean enabled,
        @jakarta.validation.constraints.DecimalMin("0") @jakarta.validation.constraints.Digits(integer = 14, fraction = 6) BigDecimal creditsLimit,
        @Size(max = 64) String modelProvider,
        String billingSource,
        Boolean clearCreditsLimit,
        String tierPreference,
        List<String> allowedModels
    ) {
        public UpdateApiKeyRequest(String name, Boolean enabled, BigDecimal creditsLimit, String modelProvider) {
            this(name, enabled, creditsLimit, modelProvider, null, false, null, null);
        }
        public UpdateApiKeyRequest(String name, Boolean enabled, BigDecimal creditsLimit, String modelProvider, String billingSource) {
            this(name, enabled, creditsLimit, modelProvider, billingSource, false, null, null);
        }
        public UpdateApiKeyRequest(
            String name,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Boolean clearCreditsLimit
        ) {
            this(name, enabled, creditsLimit, modelProvider, billingSource, clearCreditsLimit, null, null);
        }
        public UpdateApiKeyRequest(
            String name,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Boolean clearCreditsLimit,
            String tierPreference
        ) {
            this(name, enabled, creditsLimit, modelProvider, billingSource, clearCreditsLimit, tierPreference, null);
        }
    }

    /** {@code tierPreference} and {@code allowedModels} are left out when unset. */
    public record CreatedApiKeyResponse(
        String keyId,
        String userId,
        String name,
        String key,
        String keyPrefix,
        Boolean enabled,
        BigDecimal creditsLimit,
        String modelProvider,
        String billingSource,
        Instant createdAt,
        String tierPreference,
        List<String> allowedModels
    ) {
        public CreatedApiKeyResponse(
            String keyId,
            String userId,
            String name,
            String key,
            String keyPrefix,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Instant createdAt,
            String tierPreference
        ) {
            this(keyId, userId, name, key, keyPrefix, enabled, creditsLimit, modelProvider, billingSource, createdAt, tierPreference, null);
        }

        public CreatedApiKeyResponse(
            String keyId,
            String userId,
            String name,
            String key,
            String keyPrefix,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Instant createdAt
        ) {
            this(keyId, userId, name, key, keyPrefix, enabled, creditsLimit, modelProvider, billingSource, createdAt, null, null);
        }
    }

    /** {@code tierPreference} and {@code allowedModels} are left out when unset. */
    public record ApiKeyResponse(
        String keyId,
        String userId,
        String name,
        String key,
        String keyPrefix,
        Boolean enabled,
        BigDecimal creditsLimit,
        String modelProvider,
        String billingSource,
        Long totalRequests,
        BigDecimal totalCredits,
        Long totalInputTokens,
        Long totalOutputTokens,
        Instant lastUsedAt,
        Instant createdAt,
        Instant updatedAt,
        String tierPreference,
        List<String> allowedModels
    ) {
        public ApiKeyResponse(
            String keyId,
            String userId,
            String name,
            String key,
            String keyPrefix,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Long totalRequests,
            BigDecimal totalCredits,
            Long totalInputTokens,
            Long totalOutputTokens,
            Instant lastUsedAt,
            Instant createdAt,
            Instant updatedAt,
            String tierPreference
        ) {
            this(keyId, userId, name, key, keyPrefix, enabled, creditsLimit, modelProvider, billingSource, totalRequests,
                totalCredits, totalInputTokens, totalOutputTokens, lastUsedAt, createdAt, updatedAt, tierPreference, null);
        }

        public ApiKeyResponse(
            String keyId,
            String userId,
            String name,
            String key,
            String keyPrefix,
            Boolean enabled,
            BigDecimal creditsLimit,
            String modelProvider,
            String billingSource,
            Long totalRequests,
            BigDecimal totalCredits,
            Long totalInputTokens,
            Long totalOutputTokens,
            Instant lastUsedAt,
            Instant createdAt,
            Instant updatedAt
        ) {
            this(keyId, userId, name, key, keyPrefix, enabled, creditsLimit, modelProvider, billingSource, totalRequests,
                totalCredits, totalInputTokens, totalOutputTokens, lastUsedAt, createdAt, updatedAt, null, null);
        }
    }
}
