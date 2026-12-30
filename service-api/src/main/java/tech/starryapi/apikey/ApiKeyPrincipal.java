package tech.starryapi.apikey;

import java.math.BigDecimal;
import java.util.List;

/**
 * The caller a request is made as.
 *
 * @param tierPreference the source pool the key's owner prefers (design 6.1), written as a model suffix is: {@code auto},
 *     a pool identifier, {@code L<N>} or {@code <N>}, optionally followed by {@code +}; null for a principal that cannot
 *     have one, which is read as {@code auto}
 * @param allowedModels optional subset of model IDs within {@code modelProvider} that this key may access; empty means
 *     every enabled model of {@code modelProvider} is allowed
 */
public record ApiKeyPrincipal(
    String keyId,
    String userId,
    String role,
    String name,
    BigDecimal creditsLimit,
    BigDecimal totalCredits,
    BigDecimal balance,
    String modelProvider,
    boolean hasActiveSubscription,
    String billingSource,
    String tierPreference,
    List<String> allowedModels
) {

    private static final String USER_ROLE = "USER";

    public ApiKeyPrincipal {
        allowedModels = allowedModels == null || allowedModels.isEmpty() ? List.of() : List.copyOf(allowedModels);
    }

    public ApiKeyPrincipal(String keyId, String userId, String role, String name, BigDecimal creditsLimit,
        BigDecimal totalCredits, BigDecimal balance, String modelProvider, boolean hasActiveSubscription,
        String billingSource, String tierPreference) {
        this(keyId, userId, role, name, creditsLimit, totalCredits, balance, modelProvider, hasActiveSubscription,
            billingSource, tierPreference, List.of());
    }

    public ApiKeyPrincipal(String keyId, String userId, String role, String name, BigDecimal creditsLimit,
        BigDecimal totalCredits, BigDecimal balance, String modelProvider, boolean hasActiveSubscription,
        String billingSource) {
        this(keyId, userId, role, name, creditsLimit, totalCredits, balance, modelProvider, hasActiveSubscription,
            billingSource, null, List.of());
    }

    public ApiKeyPrincipal(String keyId, String userId, String role, String name, BigDecimal creditsLimit,
        BigDecimal totalCredits, BigDecimal balance, String modelProvider, boolean hasActiveSubscription) {
        this(keyId, userId, role, name, creditsLimit, totalCredits, balance, modelProvider, hasActiveSubscription,
            "BALANCE", null, List.of());
    }

    public boolean usesCodingPlan() { return "CODING_PLAN".equals(billingSource); }

    public ApiKeyPrincipal(String keyId, String name, BigDecimal creditsLimit, BigDecimal totalCredits) {
        this(keyId, null, null, name, creditsLimit, totalCredits, BigDecimal.ZERO, "*", false);
    }

    public ApiKeyPrincipal(
        String keyId,
        String userId,
        String role,
        String name,
        BigDecimal creditsLimit,
        BigDecimal totalCredits,
        BigDecimal balance
    ) {
        this(keyId, userId, role, name, creditsLimit, totalCredits, balance, "*", false);
    }

    public ApiKeyPrincipal(
        String keyId,
        String userId,
        String role,
        String name,
        BigDecimal creditsLimit,
        BigDecimal totalCredits,
        BigDecimal balance,
        String modelProvider
    ) {
        this(keyId, userId, role, name, creditsLimit, totalCredits, balance, modelProvider, false);
    }

    public boolean requiresBalance() {
        return userId != null && USER_ROLE.equalsIgnoreCase(role);
    }
}
