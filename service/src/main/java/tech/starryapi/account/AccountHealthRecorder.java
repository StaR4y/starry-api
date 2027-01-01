package tech.starryapi.account;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountPoolService.RequestFailureRecord;
import tech.starryapi.account.AccountPoolService.UpstreamErrorType;
import tech.starryapi.config.ProxyProperties;

/**
 * Writes account health, quota and suspension after a request or a test. Selection stays on {@link AccountPoolService};
 * this class only persists the outcome and hands the updated row back so the pool cache can follow.
 */
final class AccountHealthRecorder {

    private final R2dbcEntityTemplate template;
    private final ProxyProperties properties;
    private final Consumer<ProxyAccountEntity> onUpdated;

    AccountHealthRecorder(
        R2dbcEntityTemplate template,
        ProxyProperties properties,
        Consumer<ProxyAccountEntity> onUpdated
    ) {
        this.template = template;
        this.properties = properties;
        this.onUpdated = onUpdated;
    }

    Mono<Void> recordSuccess(String accountId, long tokens) {
        long safeTokens = Math.max(tokens, 0);
        Instant totalQuotaResetAt = nextTotalQuotaResetAt();
        String sql = """
            UPDATE proxy_accounts
            SET request_count = request_count + 1,
                error_count = 0,
                quota_used = CASE
                    WHEN quota_reset_at IS NOT NULL AND quota_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_used, 0) + :tokens
                END,
                quota_reset_at = CASE
                    WHEN quota_reset_at IS NOT NULL AND quota_reset_at <= CURRENT_TIMESTAMP
                        THEN :totalQuotaResetAt
                    ELSE quota_reset_at
                END,
                quota_5h_used = CASE
                    WHEN quota_5h_reset_at IS NULL OR quota_5h_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_5h_used, 0) + :tokens
                END,
                quota_5h_reset_at = CASE
                    WHEN quota_5h_reset_at IS NULL OR quota_5h_reset_at <= CURRENT_TIMESTAMP
                        THEN CURRENT_TIMESTAMP + INTERVAL '5 hours'
                    ELSE quota_5h_reset_at
                END,
                quota_7d_used = CASE
                    WHEN quota_7d_reset_at IS NULL OR quota_7d_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_7d_used, 0) + :tokens
                END,
                quota_7d_reset_at = CASE
                    WHEN quota_7d_reset_at IS NULL OR quota_7d_reset_at <= CURRENT_TIMESTAMP
                        THEN CURRENT_TIMESTAMP + INTERVAL '7 days'
                    ELSE quota_7d_reset_at
                END,
                last_used_at = CURRENT_TIMESTAMP,
                updated_at = clock_timestamp()
            WHERE account_id = :accountId
            RETURNING *
            """;
        return template.getDatabaseClient().sql(sql)
            .bind("tokens", safeTokens)
            .bind("totalQuotaResetAt", totalQuotaResetAt)
            .bind("accountId", accountId)
            .map((row, metadata) -> template.getConverter().read(ProxyAccountEntity.class, row, metadata))
            .one()
            .doOnNext(onUpdated)
            .then();
    }

    Mono<Void> recordTestSuccess(String accountId, long tokens, boolean updateStatus) {
        if (!updateStatus) {
            return recordSuccess(accountId, tokens);
        }
        long safeTokens = Math.max(tokens, 0);
        Instant totalQuotaResetAt = nextTotalQuotaResetAt();
        String sql = """
            UPDATE proxy_accounts
            SET request_count = request_count + 1,
                error_count = 0,
                quota_used = CASE
                    WHEN quota_reset_at IS NOT NULL AND quota_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_used, 0) + :tokens
                END,
                quota_reset_at = CASE
                    WHEN quota_reset_at IS NOT NULL AND quota_reset_at <= CURRENT_TIMESTAMP
                        THEN :totalQuotaResetAt
                    ELSE quota_reset_at
                END,
                quota_5h_used = CASE
                    WHEN quota_5h_reset_at IS NULL OR quota_5h_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_5h_used, 0) + :tokens
                END,
                quota_5h_reset_at = CASE
                    WHEN quota_5h_reset_at IS NULL OR quota_5h_reset_at <= CURRENT_TIMESTAMP
                        THEN CURRENT_TIMESTAMP + INTERVAL '5 hours'
                    ELSE quota_5h_reset_at
                END,
                quota_7d_used = CASE
                    WHEN quota_7d_reset_at IS NULL OR quota_7d_reset_at <= CURRENT_TIMESTAMP
                        THEN :tokens
                    ELSE COALESCE(quota_7d_used, 0) + :tokens
                END,
                quota_7d_reset_at = CASE
                    WHEN quota_7d_reset_at IS NULL OR quota_7d_reset_at <= CURRENT_TIMESTAMP
                        THEN CURRENT_TIMESTAMP + INTERVAL '7 days'
                    ELSE quota_7d_reset_at
                END,
                enabled = TRUE,
                quota_exhausted_at = NULL,
                suspended_at = NULL,
                suspend_reason = NULL,
                suspend_message = NULL,
                last_used_at = CURRENT_TIMESTAMP,
                updated_at = clock_timestamp()
            WHERE account_id = :accountId
            RETURNING *
            """;
        return template.getDatabaseClient().sql(sql)
            .bind("tokens", safeTokens)
            .bind("totalQuotaResetAt", totalQuotaResetAt)
            .bind("accountId", accountId)
            .map((row, metadata) -> template.getConverter().read(ProxyAccountEntity.class, row, metadata))
            .one()
            .doOnNext(onUpdated)
            .then();
    }

    Mono<Void> recordError(String accountId, UpstreamErrorType type, Integer statusCode, boolean rateLimitIsQuota) {
        if (type == UpstreamErrorType.FATAL) {
            return Mono.empty();
        }
        String sql = """
            UPDATE proxy_accounts
            SET error_count = COALESCE(error_count, 0) + 1,
                quota_exhausted_at = CASE WHEN :quotaError THEN CURRENT_TIMESTAMP ELSE quota_exhausted_at END,
                -- Without a reset time the exhausted window never ends (NULL counts as "still active"), so the
                -- account would stay out of rotation until someone re-enables it by hand.
                quota_reset_at = CASE
                    WHEN :quotaError AND (quota_reset_at IS NULL OR quota_reset_at <= CURRENT_TIMESTAMP)
                        THEN :totalQuotaResetAt
                    ELSE quota_reset_at
                END,
                last_used_at = CURRENT_TIMESTAMP,
                updated_at = clock_timestamp()
            WHERE account_id = :accountId
            RETURNING *
            """;
        boolean quotaError = isQuotaStatus(statusCode, rateLimitIsQuota);
        return template.getDatabaseClient().sql(sql)
            .bind("quotaError", quotaError)
            .bind("totalQuotaResetAt", nextTotalQuotaResetAt())
            .bind("accountId", accountId)
            .map((row, metadata) -> template.getConverter().read(ProxyAccountEntity.class, row, metadata))
            .one()
            .doOnNext(onUpdated)
            .then();
    }

    Mono<RequestFailureRecord> recordRequestFailure(
        String accountId,
        UpstreamErrorType type,
        Integer statusCode,
        String message,
        boolean rateLimitIsQuota,
        AccountPoolRequestContext context,
        AccountPoolPolicyService poolPolicyService
    ) {
        Instant now = Instant.now();
        boolean quotaFailure = isQuotaStatus(statusCode, rateLimitIsQuota);
        boolean authFailure = isAuthStatus(statusCode) && type == UpstreamErrorType.FATAL;
        boolean suspended = authFailure;
        boolean circuitScopedFailure = context != null
            && poolPolicyService != null
            && poolPolicyService.isActive(context)
            && AccountPoolService.isCircuitBreakerFailure(type, statusCode);
        String sql = """
            UPDATE proxy_accounts
            SET error_count = CASE
                    WHEN :circuitScopedFailure
                        AND LOWER(COALESCE(pool_tier, 'primary')) NOT IN ('secondary', '2', 'level2')
                        THEN COALESCE(error_count, 0)
                    ELSE COALESCE(error_count, 0) + 1
                END,
                last_used_at = :now,
                enabled = CASE WHEN :suspended THEN FALSE ELSE enabled END,
                quota_exhausted_at = CASE
                    WHEN :quotaFailure THEN :now
                    WHEN :authFailure THEN NULL
                    ELSE quota_exhausted_at
                END,
                quota_reset_at = CASE
                    WHEN :quotaFailure AND (quota_reset_at IS NULL OR quota_reset_at <= :now)
                        THEN :totalQuotaResetAt
                    ELSE quota_reset_at
                END,
                suspended_at = CASE WHEN :suspended THEN :now ELSE suspended_at END,
                suspend_reason = CASE
                    WHEN :quotaFailure THEN 'QUOTA_EXHAUSTED'
                    WHEN :authFailure THEN 'AUTH_FAILED'
                    ELSE suspend_reason
                END,
                suspend_message = CASE WHEN :suspended THEN :message ELSE suspend_message END,
                updated_at = clock_timestamp()
            WHERE account_id = :accountId
            RETURNING *
            """;
        var spec = template.getDatabaseClient().sql(sql)
            .bind("now", now)
            .bind("totalQuotaResetAt", nextTotalQuotaResetAt())
            .bind("suspended", suspended)
            .bind("quotaFailure", quotaFailure)
            .bind("authFailure", authFailure)
            .bind("circuitScopedFailure", circuitScopedFailure)
            .bind("accountId", accountId);
        spec = message == null ? spec.bindNull("message", String.class) : spec.bind("message", message);
        return spec
            .map((row, metadata) -> template.getConverter().read(ProxyAccountEntity.class, row, metadata))
            .one()
            .doOnNext(onUpdated)
            .map(updated -> new RequestFailureRecord(
                updated.getAccountId(),
                Optional.ofNullable(updated.getErrorCount()).orElse(0),
                statusCode,
                suspended
            ));
    }

    Mono<Void> recordTestFailure(
        String accountId,
        UpstreamErrorType type,
        Integer statusCode,
        String message,
        boolean updateStatus,
        boolean rateLimitIsQuota,
        boolean credentialWordsDisable
    ) {
        if (!updateStatus || (Integer.valueOf(429).equals(statusCode) && !rateLimitIsQuota)) {
            return recordError(accountId, type, statusCode, rateLimitIsQuota);
        }
        Instant now = Instant.now();
        boolean quotaFailure = isQuotaStatus(statusCode, rateLimitIsQuota);
        boolean permanentCredentialFailure = credentialWordsDisable && isAuthStatus(statusCode)
            && hasPermanentCredentialEvidence(message);
        String sql = """
            UPDATE proxy_accounts
            SET error_count = COALESCE(error_count, 0) + 1,
                last_used_at = :now,
                enabled = CASE WHEN :permanentCredentialFailure THEN FALSE ELSE enabled END,
                quota_exhausted_at = CASE
                    WHEN :quotaFailure THEN :now
                    WHEN :permanentCredentialFailure THEN NULL
                    ELSE quota_exhausted_at
                END,
                quota_reset_at = CASE
                    WHEN :quotaFailure AND (quota_reset_at IS NULL OR quota_reset_at <= :now)
                        THEN :totalQuotaResetAt
                    ELSE quota_reset_at
                END,
                suspended_at = CASE WHEN :permanentCredentialFailure THEN :now ELSE suspended_at END,
                suspend_reason = CASE
                    WHEN :quotaFailure THEN 'QUOTA_EXHAUSTED'
                    WHEN :permanentCredentialFailure THEN 'AUTH_FAILED'
                    ELSE suspend_reason
                END,
                suspend_message = CASE
                    WHEN :permanentCredentialFailure THEN :message
                    ELSE suspend_message
                END,
                updated_at = clock_timestamp()
            WHERE account_id = :accountId
            RETURNING *
            """;
        var spec = template.getDatabaseClient().sql(sql)
            .bind("now", now)
            .bind("totalQuotaResetAt", nextTotalQuotaResetAt())
            .bind("quotaFailure", quotaFailure)
            .bind("permanentCredentialFailure", permanentCredentialFailure)
            .bind("accountId", accountId);
        spec = message == null ? spec.bindNull("message", String.class) : spec.bind("message", message);
        return spec
            .map((row, metadata) -> template.getConverter().read(ProxyAccountEntity.class, row, metadata))
            .one()
            .doOnNext(onUpdated)
            .then();
    }

    static boolean isQuotaStatus(Integer statusCode, boolean rateLimitIsQuota) {
        return statusCode != null && (statusCode == 402 || (statusCode == 429 && rateLimitIsQuota));
    }

    static boolean isAuthStatus(Integer statusCode) {
        return statusCode != null && (statusCode == 401 || statusCode == 403);
    }

    static boolean hasPermanentCredentialEvidence(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String normalized = message.toLowerCase(Locale.ROOT);
        return normalized.contains("token_revoked")
            || normalized.contains("token revoked")
            || normalized.contains("token_invalidated")
            || normalized.contains("organization disabled")
            || normalized.contains("account disabled")
            || normalized.contains("credential has been revoked")
            || normalized.contains("access permanently revoked");
    }

    private Instant nextTotalQuotaResetAt() {
        Duration reset = Optional.ofNullable(properties.getQuotaReset()).orElse(Duration.ofHours(1));
        return Instant.now().plus(reset);
    }
}
