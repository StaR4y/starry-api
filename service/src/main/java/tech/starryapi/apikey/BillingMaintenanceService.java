package tech.starryapi.apikey;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.SystemMaintenanceTaskGate;

@Service
public class BillingMaintenanceService {

    static final String AUTO_RESOLVE_ACTOR = "system:billing-maintenance";
    private static final Logger log = LoggerFactory.getLogger(BillingMaintenanceService.class);
    private static final int SWEEP_BATCH_LIMIT = 100;
    private static final int MAX_SWEEP_BATCHES = 5;
    private static final Duration MAX_AUTO_RESOLVE_AGE = Duration.ofDays(365);
    private static final int MAX_ORIGINAL_REASON_LENGTH = 200;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]+");

    private final DatabaseClient db;
    private final SystemMaintenanceTaskGate gate;
    private final BillingProperties properties;
    private final AtomicBoolean maintenanceRunning = new AtomicBoolean();

    public BillingMaintenanceService(DatabaseClient db, SystemMaintenanceTaskGate gate) {
        this(db, gate, new BillingProperties());
    }

    @Autowired
    public BillingMaintenanceService(
        DatabaseClient db,
        SystemMaintenanceTaskGate gate,
        @Autowired(required = false) BillingProperties properties
    ) {
        this.db = db;
        this.gate = gate;
        this.properties = properties == null ? new BillingProperties() : properties;
    }

    @Scheduled(fixedDelayString = "${starry.billing.recovery-delay-ms:60000}")
    public void recover() {
        gate.whenOperational(() -> {
            if (!maintenanceRunning.compareAndSet(false, true)) {
                return Mono.empty();
            }
            return Mono.defer(this::recoverExpiredLeases)
                .onErrorResume(error -> {
                    log.warn("Expired billing lease recovery failed", error);
                    return Mono.empty();
                })
                .then(Mono.defer(this::autoResolveReviewsOnce)
                    .onErrorResume(error -> {
                        log.warn("Aged billing review auto-resolution failed", error);
                        return Mono.just(0);
                    }))
                .then()
                .doFinally(signal -> maintenanceRunning.set(false));
        })
            .doOnError(error -> log.warn("Billing reservation maintenance failed", error))
            .subscribe(ignored -> {}, error -> {});
    }

    Mono<Void> recoverExpiredLeases() {
        return recoverExpiredLeasesBatch(0, null, null);
    }

    private Mono<Void> recoverExpiredLeasesBatch(int batchIndex, Instant afterExpiresAt, String afterHash) {
        if (batchIndex >= MAX_SWEEP_BATCHES) {
            return Mono.empty();
        }
        DatabaseClient.GenericExecuteSpec query = afterExpiresAt == null
            ? db.sql("""
                SELECT request_hash, expires_at
                FROM billing_reservations
                WHERE status IN ('RESERVED', 'DISPATCHED')
                  AND expires_at < clock_timestamp()
                ORDER BY expires_at, request_hash
                LIMIT :limit
                """)
            : db.sql("""
                SELECT request_hash, expires_at
                FROM billing_reservations
                WHERE status IN ('RESERVED', 'DISPATCHED')
                  AND expires_at < clock_timestamp()
                  AND (expires_at > :afterExpiresAt OR (expires_at = :afterExpiresAt AND request_hash > :afterHash))
                ORDER BY expires_at, request_hash
                LIMIT :limit
                """)
                .bind("afterExpiresAt", afterExpiresAt)
                .bind("afterHash", afterHash);

        return query.bind("limit", SWEEP_BATCH_LIMIT)
            .map((row, metadata) -> new ExpiredLease(
                row.get("request_hash", String.class),
                instantValue(row.get("expires_at"))
            ))
            .all()
            .collectList()
            .flatMap(items -> {
                if (items.isEmpty()) {
                    return Mono.empty();
                }
                return Flux.fromIterable(items)
                    .concatMap(item -> db.sql("SELECT starry_api.release_api_reservation(:hash, FALSE, 'Reservation lease expired') AS result")
                        .bind("hash", item.hash())
                        .map((row, metadata) -> row.get("result", String.class))
                        .one()
                        .defaultIfEmpty("")
                        .onErrorResume(error -> {
                            log.warn("Could not recover expired billing lease {}", item.hash(), error);
                            return Mono.just("");
                        }))
                    .then(Mono.defer(() -> {
                        ExpiredLease last = items.get(items.size() - 1);
                        if (items.size() < SWEEP_BATCH_LIMIT || last.expiresAt() == null || last.hash() == null) {
                            return Mono.empty();
                        }
                        return recoverExpiredLeasesBatch(batchIndex + 1, last.expiresAt(), last.hash());
                    }));
            });
    }

    public Mono<Integer> autoResolveReviewsOnce() {
        if (!properties.isAutoResolveEnabled()) {
            return Mono.just(0);
        }
        Duration after = properties.getAutoResolveAfter();
        BigDecimal maxReserved = properties.getAutoResolveMaxReservedCredits();
        int maxDailyCount = properties.getAutoResolveMaxDailyCountPerUser();
        BigDecimal maxDailyCredits = properties.getAutoResolveMaxDailyCreditsPerUser();
        if (after.isNegative()
            || after.compareTo(MAX_AUTO_RESOLVE_AGE) > 0
            || maxReserved.compareTo(BigDecimal.ZERO) < 0
            || maxDailyCount < 0
            || maxDailyCredits.compareTo(BigDecimal.ZERO) < 0) {
            return Mono.just(0);
        }
        boolean isWaive = properties.getAutoResolveAction() != BillingProperties.AutoResolveAction.SETTLE_RESERVED;
        if (isWaive && maxDailyCount == 0) {
            return Mono.just(0);
        }
        double minAgeSeconds = after.toMillis() / 1000.0;
        String sqlAction = isWaive ? "WAIVE" : "SETTLE";
        String reasonPrefix = isWaive
            ? "Auto-waived uncertain hold after " + formatDuration(after)
            : "Auto-settled reserved hold after " + formatDuration(after);

        return autoResolveBatch(
            0, null, null,
            sqlAction, reasonPrefix, maxReserved, minAgeSeconds, maxDailyCount, maxDailyCredits
        ).doOnNext(resolved -> {
            if (resolved > 0) {
                log.info("Auto-resolved {} aged uncertain billing review hold(s) with action={}", resolved, sqlAction);
            }
        });
    }

    private Mono<Integer> autoResolveBatch(
        int batchIndex,
        Instant afterUpdatedAt,
        String afterHash,
        String sqlAction,
        String reasonPrefix,
        BigDecimal maxReserved,
        double minAgeSeconds,
        int maxDailyCount,
        BigDecimal maxDailyCredits
    ) {
        if (batchIndex >= MAX_SWEEP_BATCHES) {
            return Mono.just(0);
        }
        DatabaseClient.GenericExecuteSpec query = buildAutoResolveCandidateQuery(
            sqlAction, afterUpdatedAt, afterHash, maxReserved, minAgeSeconds, maxDailyCount, maxDailyCredits
        );
        return query
            .map((row, metadata) -> new PendingReview(
                row.get("request_hash", String.class),
                row.get("reason", String.class),
                instantValue(row.get("updated_at"))
            ))
            .all()
            .collectList()
            .flatMap(items -> processAutoResolveBatch(
                batchIndex, items,
                sqlAction, reasonPrefix, maxReserved, minAgeSeconds, maxDailyCount, maxDailyCredits
            ));
    }

    private DatabaseClient.GenericExecuteSpec buildAutoResolveCandidateQuery(
        String sqlAction,
        Instant afterUpdatedAt,
        String afterHash,
        BigDecimal maxReserved,
        double minAgeSeconds,
        int maxDailyCount,
        BigDecimal maxDailyCredits
    ) {
        String keysetClause = afterUpdatedAt == null
            ? ""
            : "  AND (r.updated_at > :afterUpdatedAt OR (r.updated_at = :afterUpdatedAt AND r.request_hash > :afterHash))\n";
        DatabaseClient.GenericExecuteSpec spec;
        if ("WAIVE".equals(sqlAction)) {
            spec = db.sql("""
                WITH waived_24h AS (
                    SELECT br.user_id,
                           COUNT(*)::bigint AS cnt,
                           COALESCE(SUM(br.reserved_credits), 0) AS credits
                    FROM billing_review_actions a
                    JOIN billing_reservations br ON br.request_hash = a.request_hash
                    WHERE a.actor_id = :actor
                      AND a.action = 'WAIVE'
                      AND a.created_at >= clock_timestamp() - interval '24 hours'
                    GROUP BY br.user_id
                )
                SELECT r.request_hash, r.reason, r.updated_at
                FROM billing_reservations r
                LEFT JOIN waived_24h w ON w.user_id = r.user_id
                WHERE r.status = 'REVIEW_REQUIRED'
                  AND r.actual_credits IS NULL
                  AND r.reserved_credits <= :maxReserved
                  AND r.updated_at <= clock_timestamp() - make_interval(secs => CAST(:minAgeSeconds AS double precision))
                  AND COALESCE(w.cnt, 0) < :maxDailyCount
                  AND COALESCE(w.credits, 0) + r.reserved_credits <= :maxDailyCredits
                """ + keysetClause + """
                ORDER BY r.updated_at, r.request_hash
                LIMIT :limit
                """)
                .bind("actor", AUTO_RESOLVE_ACTOR)
                .bind("maxDailyCount", maxDailyCount)
                .bind("maxDailyCredits", maxDailyCredits);
        } else {
            spec = db.sql("""
                SELECT r.request_hash, r.reason, r.updated_at
                FROM billing_reservations r
                WHERE r.status = 'REVIEW_REQUIRED'
                  AND r.actual_credits IS NULL
                  AND r.reserved_credits <= :maxReserved
                  AND r.updated_at <= clock_timestamp() - make_interval(secs => CAST(:minAgeSeconds AS double precision))
                  AND r.served_tier_ref IS NULL
                  AND r.last_dispatched_tier_ref IS NULL
                  AND COALESCE(jsonb_typeof(r.pricing -> 'tierPlan'), '') <> 'object'
                """ + keysetClause + """
                ORDER BY r.updated_at, r.request_hash
                LIMIT :limit
                """);
        }
        spec = spec
            .bind("maxReserved", maxReserved)
            .bind("minAgeSeconds", minAgeSeconds)
            .bind("limit", SWEEP_BATCH_LIMIT);
        if (afterUpdatedAt != null) {
            spec = spec.bind("afterUpdatedAt", afterUpdatedAt).bind("afterHash", afterHash);
        }
        return spec;
    }

    private Mono<Integer> processAutoResolveBatch(
        int batchIndex,
        List<PendingReview> items,
        String sqlAction,
        String reasonPrefix,
        BigDecimal maxReserved,
        double minAgeSeconds,
        int maxDailyCount,
        BigDecimal maxDailyCredits
    ) {
        if (items.isEmpty()) {
            return Mono.just(0);
        }
        return Flux.fromIterable(items)
            .concatMap(item -> {
                String sanitized = sanitizeReason(item.reason());
                String fullReason = sanitized.isEmpty()
                    ? reasonPrefix
                    : reasonPrefix + " (" + sanitized + ")";
                return db.sql("""
                    SELECT starry_api.auto_resolve_billing_review(
                        :hash, :actor, :action, :reason, :maxReserved,
                        CAST(:minAgeSeconds AS double precision), :maxDailyCount, :maxDailyCredits
                    ) AS result
                    """)
                    .bind("hash", item.hash())
                    .bind("actor", AUTO_RESOLVE_ACTOR)
                    .bind("action", sqlAction)
                    .bind("reason", fullReason)
                    .bind("maxReserved", maxReserved)
                    .bind("minAgeSeconds", minAgeSeconds)
                    .bind("maxDailyCount", maxDailyCount)
                    .bind("maxDailyCredits", maxDailyCredits)
                    .map((row, metadata) -> row.get("result", String.class))
                    .one()
                    .defaultIfEmpty("")
                    .doOnNext(result -> {
                        if (!isExpectedAutoResolveResult(result)) {
                            log.warn("Unexpected result '{}' while auto-resolving billing review {}", result, item.hash());
                        }
                    })
                    .onErrorResume(error -> {
                        log.warn("Could not auto-resolve billing review {}", item.hash(), error);
                        return Mono.just("ERROR");
                    });
            })
            .filter(BillingMaintenanceService::isResolvedStatus)
            .count()
            .map(Long::intValue)
            .flatMap(batchResolved -> {
                PendingReview last = items.get(items.size() - 1);
                if (items.size() < SWEEP_BATCH_LIMIT || last.updatedAt() == null || last.hash() == null) {
                    return Mono.just(batchResolved);
                }
                return autoResolveBatch(
                    batchIndex + 1, last.updatedAt(), last.hash(),
                    sqlAction, reasonPrefix, maxReserved, minAgeSeconds, maxDailyCount, maxDailyCredits
                ).map(nextResolved -> batchResolved + nextResolved);
            });
    }

    private static boolean isResolvedStatus(String result) {
        return "RELEASED".equals(result) || "ACCOUNTED".equals(result) || "ALREADY_ACCOUNTED".equals(result);
    }

    private static boolean isExpectedAutoResolveResult(String result) {
        return isResolvedStatus(result)
            || "BILLING_REVIEW_SKIPPED".equals(result)
            || "BILLING_REQUEST_FINISHED".equals(result);
    }

    private static String sanitizeReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = CONTROL_CHARS.matcher(raw).replaceAll(" ").trim();
        if (cleaned.length() > MAX_ORIGINAL_REASON_LENGTH) {
            return cleaned.substring(0, MAX_ORIGINAL_REASON_LENGTH);
        }
        return cleaned;
    }

    private static Instant instantValue(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof ZonedDateTime zonedDateTime) {
            return zonedDateTime.toInstant();
        }
        return null;
    }

    private static String formatDuration(Duration duration) {
        long minutes = duration.toMinutes();
        if (minutes > 0 && duration.toSecondsPart() == 0) {
            return minutes + "m";
        }
        return duration.toSeconds() + "s";
    }

    private record ExpiredLease(String hash, Instant expiresAt) {
    }

    private record PendingReview(String hash, String reason, Instant updatedAt) {
    }
}
