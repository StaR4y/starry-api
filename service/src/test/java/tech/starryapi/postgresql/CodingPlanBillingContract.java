package tech.starryapi.postgresql;

import static org.assertj.core.api.Assertions.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.apikey.*;
import tech.starryapi.codingplan.*;
import tech.starryapi.codingplan.CodingPlanDtos.*;
import tech.starryapi.common.ApiException;
import tech.starryapi.payment.RedemptionCodeService;
import tech.starryapi.payment.PaymentDtos.*;

@SpringBootTest(classes = CodingPlanBillingContract.TestConfiguration.class, webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.main.lazy-initialization=false", "starry.stats.aggregation-enabled=false",
    "starry.model-pricing.remote-refresh-enabled=false", "starry.model-ranking.remote-refresh-enabled=false"
})
@Timeout(60)
abstract class CodingPlanBillingContract {
    @org.springframework.context.annotation.Configuration
    @org.springframework.boot.autoconfigure.EnableAutoConfiguration
    @org.springframework.data.r2dbc.repository.config.EnableR2dbcRepositories(basePackageClasses = {ApiKeyRepository.class, tech.starryapi.payment.RedemptionCodeRepository.class})
    @org.springframework.context.annotation.Import({ApiKeyService.class, CodingPlanService.class, CodingPlanSubscriptionService.class, RedemptionCodeService.class})
    static class TestConfiguration {
        @org.springframework.context.annotation.Bean tech.starryapi.config.ProxyProperties proxyProperties() { return new tech.starryapi.config.ProxyProperties(); }
        @org.springframework.context.annotation.Bean tech.starryapi.model.ModelCatalogProvider modelCatalog() { return new tech.starryapi.model.DefaultModelCatalogProvider(); }
    }
    @Autowired DatabaseClient db;
    @Autowired org.flywaydb.core.Flyway flyway;
    @Autowired ApiKeyService keys;
    @Autowired CodingPlanService plans;
    @Autowired CodingPlanSubscriptionService subscriptions;
    @Autowired RedemptionCodeService codes;

    @Test void balanceKeyNeverConsumesSubscriptionAndRefundsUnusedHold() {
        var user=user("10"); var plan=plan("5", "Anthropic"); var sub=subscriptions.grant(user.userId(),plan.planId(),user).block();
        var key=key(user,"BALANCE","Anthropic");
        keys.reserveUsage(key,"balance",new BigDecimal("2"),"{}").block();
        assertThat(balance(user)).isEqualByComparingTo("8");
        keys.accountUsage(key,"balance",new BigDecimal("0.5"),3,4).block();
        keys.accountUsage(key,"balance",new BigDecimal("0.5"),3,4).block();
        assertThat(balance(user)).isEqualByComparingTo("9.5");
        assertThat(subscriptions.listByUser(user.userId()).blockFirst().usedCredits()).isEqualByComparingTo("0");
        assertThat(subscriptions.ledger(sub.subscriptionId(),user.userId(),0).collectList().block()).hasSize(1);
    }

    @Test void codingPlanUsesMultipleSubscriptionsWithoutBalanceFallback() {
        var user=user("10"); var first=plan("0.25","Anthropic"); var second=plan("0.5","Anthropic");
        subscriptions.grant(user.userId(),first.planId(),user).block(); subscriptions.grant(user.userId(),second.planId(),user).block();
        var key=key(user,"CODING_PLAN","Anthropic");
        keys.reserveUsage(key,"split",new BigDecimal("0.6"),"{}").block();
        keys.accountUsage(key,"split",new BigDecimal("0.5"),1,2).block();
        var current=subscriptions.listByUser(user.userId()).collectList().block();
        assertThat(current.stream().map(CodingPlanSubscriptionResponse::usedCredits).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("0.5");
        assertThat(balance(user)).isEqualByComparingTo("10");
        assertThatThrownBy(()->keys.reserveUsage(key,"too-much",BigDecimal.ONE,"{}").block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getCode()).isEqualTo("CODING_PLAN_QUOTA_EXCEEDED"));
    }

    @Test void simultaneousKeysCannotOverspendSharedBalance() {
        var user=user("1"); var a=key(user,"BALANCE","OpenAI"); var b=key(user,"BALANCE","OpenAI");
        var results=Flux.range(0,24).flatMap(i->keys.reserveUsage(i%2==0?a:b,"parallel-"+i,new BigDecimal("0.2"),"{}")
            .thenReturn(true).onErrorReturn(false),24).collectList().block();
        assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(5);
        assertThat(balance(user)).isEqualByComparingTo("0");
    }

    @Test void simultaneousCodingPlanReservationsCannotOverspend() {
        var user=user("10"); var plan=plan("1","OpenAI"); subscriptions.grant(user.userId(),plan.planId(),user).block();
        var a=key(user,"CODING_PLAN","OpenAI"); var b=key(user,"CODING_PLAN","OpenAI");
        var results=Flux.range(0,24).flatMap(i->keys.reserveUsage(i%2==0?a:b,"quota-"+i,new BigDecimal("0.2"),"{}")
            .thenReturn(true).onErrorReturn(false),24).collectList().block();
        assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(5);
        assertThat(subscriptions.listByUser(user.userId()).blockFirst().reservedCredits()).isEqualByComparingTo("1");
        assertThat(balance(user)).isEqualByComparingTo("10");
    }

    @Test void purchaseIsIdempotentAcrossConcurrentRetries() {
        var user=user("10"); var plan=plan("5","OpenAI");
        var results=Flux.range(0,12).flatMap(i->subscriptions.purchase(user,plan.planId(),plan.version(),"same-purchase"),12).collectList().block();
        assertThat(results.stream().map(r->r.subscription().subscriptionId()).distinct().count()).isEqualTo(1);
        assertThat(balance(user)).isEqualByComparingTo("9");
        var another=plan("5","OpenAI");
        assertThatThrownBy(()->subscriptions.purchase(user,another.planId(),another.version(),"same-purchase").block()).isInstanceOf(ApiException.class);
    }

    @Test void oldSubscriptionAndRedemptionKeepPublishedTerms() {
        var user=user("10"); var plan=plan("5","Anthropic");
        var purchase=subscriptions.purchase(user,plan.planId(),plan.version(),"original").block();
        var code=codes.create(user,new CreateRedemptionCodeRequest(null,plan.planId(),1,null)).block().codes().getFirst();
        var revised=plans.update(plan.planId(),new UpdateCodingPlanRequest("Changed",null,null,null,new BigDecimal("99"),List.of("OpenAI"),null,false)).block();
        assertThat(revised.version()).isEqualTo(2);
        assertThat(subscriptions.listByUser(user.userId()).blockFirst().allowedProviders()).containsExactly("Anthropic");
        var other=user("0"); var redeemed=codes.redeem(other,new RedeemCodeRequest(code.code())).block();
        assertThat(redeemed.subscriptionId()).isNotBlank();
        assertThat(subscriptions.listByUser(other.userId()).blockFirst().quotaCredits()).isEqualByComparingTo("5");
        assertThatThrownBy(()->subscriptions.purchase(user,plan.planId(),plan.version(),"new-purchase").block()).isInstanceOf(ApiException.class);
        assertThat(purchase.subscription().planVersion()).isEqualTo(1);
    }

    @Test void exhaustionActivatesQueuedTermAndAuditsIt() {
        var user=user("10"); var plan=plan("1","Anthropic");
        subscriptions.purchase(user,plan.planId(),plan.version(),"first").block();
        var second=subscriptions.purchase(user,plan.planId(),plan.version(),"second").block();
        assertThat(second.subscription().status()).isEqualTo("SCHEDULED");
        var key=key(user,"CODING_PLAN","Anthropic");
        keys.reserveUsage(key,"exhaust",BigDecimal.ONE,"{}").block(); keys.accountUsage(key,"exhaust",BigDecimal.ONE,1,1).block();
        assertThat(subscriptions.listByUser(user.userId()).filter(s->s.subscriptionId().equals(second.subscription().subscriptionId())).blockFirst().status()).isEqualTo("ACTIVE");
        assertThat(subscriptions.ledger(second.subscription().subscriptionId(),user.userId(),0).collectList().block())
            .anyMatch(e->e.entryType().equals("TERM_ADVANCED"));
    }

    @Test void cancellationReleasesUnsentButRetainsUnknownDispatchedCost() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        keys.reserveUsage(key,"unsent",BigDecimal.ONE,"{}").block(); keys.releaseUsage(key,"unsent",false,"cancel").block();
        keys.releaseUsage(key,"unsent",false,"cancel").block(); assertThat(balance(user)).isEqualByComparingTo("10");
        keys.reserveUsage(key,"sent",BigDecimal.ONE,"{}").block(); keys.markUsageDispatched(key,"sent").block();
        keys.releaseUsage(key,"sent",false,"cancel").block(); assertThat(balance(user)).isEqualByComparingTo("9");
        assertThat(reservationStatus(key,"sent")).isEqualTo("REVIEW_REQUIRED");
        // A single collateralized disconnect hold keeps its reserved credits frozen without locking the user out.
        keys.reserveUsage(key,"followup",BigDecimal.ONE,"{}").block();
        assertThat(balance(user)).isEqualByComparingTo("8");
        keys.accountUsage(key,"followup",new BigDecimal("0.2"),1,1).block();
        keys.accountUsage(key,"sent",new BigDecimal("0.4"),1,1).block();
        assertThat(balance(user)).isEqualByComparingTo("9.4");
    }

    @Test void uncoveredDeficitReviewStillBlocksUserWithDetailedConflict() {
        var user=user("5"); var key=key(user,"BALANCE","OpenAI");
        // Add an unrelated uncertain hold alongside the deficit to verify deficit totals are not polluted.
        keys.reserveUsage(key,"uncertain-alongside",new BigDecimal("0.5"),"{}").block();
        keys.markUsageDispatched(key,"uncertain-alongside").block();
        keys.releaseUsage(key,"uncertain-alongside",false,"Client disconnected after dispatch").block();
        backdateReservation(key,"uncertain-alongside",60);

        keys.reserveUsage(key,"deficit",BigDecimal.ONE,"{}").block();
        assertThatThrownBy(()->keys.accountUsage(key,"deficit",new BigDecimal("20"),10,20).block())
            .isInstanceOfSatisfying(ApiException.class, e->assertThat(e.getCode()).isEqualTo("BILLING_REVIEW_REQUIRED"));
        assertThat(reservationStatus(key,"deficit")).isEqualTo("REVIEW_REQUIRED");
        assertThat(balance(user)).isEqualByComparingTo("3.5");

        assertThatThrownBy(()->keys.reserveUsage(key,"after-deficit",BigDecimal.ONE,"{}").block())
            .isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(409);
                assertThat(e.getCode()).isEqualTo("BILLING_REVIEW_REQUIRED");
                assertThat(e.getMessage())
                    .contains("1 笔待核对差额费用")
                    .contains("实际费用 20.0000 积分")
                    .contains("已预留 1.0000 积分")
                    .contains("最早发生于")
                    .doesNotContain("自动核销");
                assertThat(e.getDetails())
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("pendingCount", 2L)
                    .containsEntry("deficitCount", 1L)
                    .containsEntry("deficitReservedCredits", "1.000000")
                    .containsEntry("totalReservedCredits", "1.500000")
                    .containsEntry("totalActualCredits", "20.000000")
                    .doesNotContainKey("autoResolveAfterMinutes");
            });
    }

    @Test void excessiveUncertainReviewHoldsHitAntiSpamCapWithDetailedConflict() {
        var user=user("20"); var key=key(user,"BALANCE","OpenAI");
        for (int i = 0; i < 5; i++) {
            String reqId = "disconnect-" + i;
            keys.reserveUsage(key, reqId, new BigDecimal("0.5"), "{}").block();
            keys.markUsageDispatched(key, reqId).block();
            keys.releaseUsage(key, reqId, false, "Client disconnected after dispatch").block();
        }
        assertThat(balance(user)).isEqualByComparingTo("17.5");

        assertThatThrownBy(()->keys.reserveUsage(key,"disconnect-5",new BigDecimal("0.5"),"{}").block())
            .isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(409);
                assertThat(e.getCode()).isEqualTo("BILLING_REVIEW_REQUIRED");
                assertThat(e.getMessage()).contains("5 笔").contains("2.5000").contains("最早发生于").contains("自动核销");
                assertThat(e.getDetails())
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("pendingCount", 5L)
                    .containsEntry("deficitCount", 0L)
                    .doesNotContainKey("autoResolveAfterMinutes");
            });

        // Oversized holds (> 2.0 default cap) must not advertise automatic resolution.
        var bigUser = user("30");
        var bigKey = key(bigUser, "BALANCE", "OpenAI");
        for (int i = 0; i < 5; i++) {
            String reqId = "big-disconnect-" + i;
            keys.reserveUsage(bigKey, reqId, new BigDecimal("3.0"), "{}").block();
            keys.markUsageDispatched(bigKey, reqId).block();
            keys.releaseUsage(bigKey, reqId, false, "Client disconnected after dispatch").block();
        }
        assertThatThrownBy(() -> keys.reserveUsage(bigKey, "big-disconnect-5", new BigDecimal("3.0"), "{}").block())
            .isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(409);
                assertThat(e.getMessage()).contains("5 笔").contains("15.0000").doesNotContain("自动核销");
            });

        // Resolving one hold drops the open count below 5 and immediately restores access.
        String firstHash = tech.starryapi.common.Hashing.sha256(key.keyId().length() + ":" + key.keyId() + "disconnect-0");
        assertThat(db.sql("SELECT starry_api.resolve_billing_review(:hash,:actor,'WAIVE','resolved',0) AS result")
            .bind("hash", firstHash).bind("actor", user.userId())
            .map((r, m) -> r.get("result", String.class)).one().block()).isEqualTo("ACCOUNTED");
        keys.reserveUsage(key, "disconnect-5", new BigDecimal("0.5"), "{}").block();
        assertThat(balance(user)).isEqualByComparingTo("17.5");
    }

    @Test void autoResolveWaivesAgedUncertainHoldsCleanlyAndEnforcesDailyBudgetAndProtections() {
        var balanceUser = user("30");
        var balanceKey = key(balanceUser, "BALANCE", "OpenAI");
        var planUser = user("10");
        var codingPlan = plan("10", "Anthropic");
        subscriptions.grant(planUser.userId(), codingPlan.planId(), planUser).block();
        var planKey = key(planUser, "CODING_PLAN", "Anthropic");

        // 1. Aged small balance hold -> auto-waived via clean RELEASE (no phantom usage events or request stats)
        keys.reserveUsage(balanceKey, "aged-small", new BigDecimal("1.0"), "{}").block();
        keys.markUsageDispatched(balanceKey, "aged-small").block();
        keys.releaseUsage(balanceKey, "aged-small", false, "Client disconnected after dispatch").block();

        // Duplicate lease-expiry release on an existing REVIEW_REQUIRED row must NOT overwrite reason or updated_at.
        backdateReservation(balanceKey, "aged-small", 20);
        String agedHash = tech.starryapi.common.Hashing.sha256(balanceKey.keyId().length() + ":" + balanceKey.keyId() + "aged-small");
        Instant beforeDuplicateRelease = db.sql("SELECT updated_at FROM billing_reservations WHERE request_hash=:hash")
            .bind("hash", agedHash).map((r, m) -> r.get("updated_at", Instant.class)).one().block();
        assertThat(db.sql("SELECT starry_api.release_api_reservation(:hash, FALSE, 'Reservation lease expired') AS result")
            .bind("hash", agedHash).map((r, m) -> r.get("result", String.class)).one().block())
            .isEqualTo("BILLING_REVIEW_REQUIRED");
        var preservedRow = db.sql("SELECT reason, updated_at FROM billing_reservations WHERE request_hash=:hash")
            .bind("hash", agedHash)
            .map((r, m) -> java.util.Map.entry(r.get("reason", String.class), r.get("updated_at", Instant.class)))
            .one().block();
        assertThat(preservedRow.getKey()).isEqualTo("Client disconnected after dispatch");
        assertThat(preservedRow.getValue()).isEqualTo(beforeDuplicateRelease);

        // 2. Aged Coding Plan hold -> auto-waived cleanly with RELEASE ledger entry and full quota refund
        keys.reserveUsage(planKey, "aged-plan", new BigDecimal("1.17"), "{}").block();
        keys.markUsageDispatched(planKey, "aged-plan").block();
        keys.releaseUsage(planKey, "aged-plan", false, "Client disconnected after dispatch").block();

        // 3. Fresh small hold -> kept in REVIEW_REQUIRED (not aged yet)
        keys.reserveUsage(balanceKey, "fresh-small", new BigDecimal("0.5"), "{}").block();
        keys.markUsageDispatched(balanceKey, "fresh-small").block();
        keys.releaseUsage(balanceKey, "fresh-small", false, "Client disconnected after dispatch").block();

        // 4. Aged oversized hold (> 2.0 default max) -> kept for manual admin review
        keys.reserveUsage(balanceKey, "aged-big", new BigDecimal("3.0"), "{}").block();
        keys.markUsageDispatched(balanceKey, "aged-big").block();
        keys.releaseUsage(balanceKey, "aged-big", false, "Client disconnected after dispatch").block();

        // 5. Aged uncovered deficit -> NEVER auto-waived
        var deficitUser = user("5");
        var deficitKey = key(deficitUser, "BALANCE", "OpenAI");
        keys.reserveUsage(deficitKey, "aged-deficit", new BigDecimal("1.0"), "{}").block();
        assertThatThrownBy(() -> keys.accountUsage(deficitKey, "aged-deficit", new BigDecimal("25.0"), 10, 20).block())
            .isInstanceOf(ApiException.class);

        backdateReservation(balanceKey, "aged-big", 20);
        backdateReservation(planKey, "aged-plan", 20);
        backdateReservation(deficitKey, "aged-deficit", 20);

        BillingProperties props = new BillingProperties();
        BillingMaintenanceService maintenance = new BillingMaintenanceService(
            db,
            tech.starryapi.admin.SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(),
            props
        );
        int resolved = maintenance.autoResolveReviewsOnce().block();
        assertThat(resolved).isGreaterThanOrEqualTo(2);

        assertThat(reservationStatus(balanceKey, "aged-small")).isEqualTo("RELEASED");
        assertThat(reservationStatus(planKey, "aged-plan")).isEqualTo("RELEASED");
        assertThat(reservationStatus(balanceKey, "fresh-small")).isEqualTo("REVIEW_REQUIRED");
        assertThat(reservationStatus(balanceKey, "aged-big")).isEqualTo("REVIEW_REQUIRED");
        assertThat(reservationStatus(deficitKey, "aged-deficit")).isEqualTo("REVIEW_REQUIRED");

        // Auto-waive must NOT pollute total_requests, last_used_at, api_key_usage_daily, or api_usage_events.
        var keyStats = db.sql("SELECT total_requests, last_used_at, reserved_credits FROM api_keys WHERE key_id=:id")
            .bind("id", balanceKey.keyId()).fetch().one().block();
        assertThat(((Number) keyStats.get("total_requests")).longValue()).isZero();
        assertThat(keyStats.get("last_used_at")).isNull();
        assertThat((BigDecimal) keyStats.get("reserved_credits")).isEqualByComparingTo("3.5");
        assertThat(db.sql("SELECT count(*) AS n FROM api_usage_events WHERE key_id=:id")
            .bind("id", balanceKey.keyId()).map((r, m) -> r.get("n", Long.class)).one().block()).isZero();
        assertThat(db.sql("SELECT count(*) AS n FROM api_key_usage_daily WHERE key_id=:id")
            .bind("id", balanceKey.keyId()).map((r, m) -> r.get("n", Long.class)).one().block()).isZero();

        // Balance user got 1.0 refunded (30 - 0.5 fresh - 3.0 big = 26.5)
        assertThat(balance(balanceUser)).isEqualByComparingTo("26.5");
        // Coding Plan user got full 1.17 reserved quota returned with a RELEASE ledger entry (not SETTLE)
        assertThat(subscriptions.summary(planUser.userId(), "Anthropic").block().reservedCredits()).isEqualTo("0.000000");
        assertThat(subscriptions.summary(planUser.userId(), "Anthropic").block().availableCredits()).isEqualTo("10.000000");
        String planHash = tech.starryapi.common.Hashing.sha256(planKey.keyId().length() + ":" + planKey.keyId() + "aged-plan");
        var planLedgerEntry = db.sql("SELECT entry_type, actor_id FROM subscription_ledger WHERE reference_id=:hash AND entry_type='RELEASE'")
            .bind("hash", planHash).fetch().one().block();
        assertThat(planLedgerEntry).containsEntry("entry_type", "RELEASE").containsEntry("actor_id", "system:billing-maintenance");

        // Immutable audit entry recorded with system actor
        var audit = db.sql("SELECT actor_id, action, resolved_credits FROM billing_review_actions WHERE request_hash=:hash")
            .bind("hash", agedHash).fetch().one().block();
        assertThat(audit).containsEntry("actor_id", "system:billing-maintenance").containsEntry("action", "WAIVE");
        assertThat((BigDecimal) audit.get("resolved_credits")).isEqualByComparingTo("0");

        // Direct SQL guards: refuse deficits, NULL action, NaN cap, Infinity age, and oversized actor id.
        String deficitHash = tech.starryapi.common.Hashing.sha256(deficitKey.keyId().length() + ":" + deficitKey.keyId() + "aged-deficit");
        assertThat(db.sql("SELECT starry_api.auto_resolve_billing_review(:hash,'system:billing-maintenance','WAIVE','test',100,0,20,100) AS result")
            .bind("hash", deficitHash).map((r, m) -> r.get("result", String.class)).one().block())
            .isEqualTo("BILLING_REVIEW_SKIPPED");
        assertThat(db.sql("SELECT starry_api.auto_resolve_billing_review(:hash,'system:billing-maintenance',NULL,'test',100,0,20,100) AS result")
            .bind("hash", deficitHash).map((r, m) -> r.get("result", String.class)).one().block())
            .isEqualTo("BILLING_REVIEW_INVALID");
        assertThat(db.sql("SELECT starry_api.auto_resolve_billing_review(:hash,'system:billing-maintenance','WAIVE','test','NaN'::numeric,0,20,100) AS result")
            .bind("hash", deficitHash).map((r, m) -> r.get("result", String.class)).one().block())
            .isEqualTo("BILLING_REVIEW_INVALID");
        assertThat(db.sql("SELECT starry_api.auto_resolve_billing_review(:hash,'system:billing-maintenance','WAIVE','test',100,'Infinity'::double precision,20,100) AS result")
            .bind("hash", deficitHash).map((r, m) -> r.get("result", String.class)).one().block())
            .isEqualTo("BILLING_REVIEW_INVALID");

        // Per-user rolling 24h auto-waive budget stops abuse without starving other users.
        var spamUser = user("20");
        var spamKey = key(spamUser, "BALANCE", "OpenAI");
        var honestUser = user("20");
        var honestKey = key(honestUser, "BALANCE", "OpenAI");
        for (int i = 0; i < 3; i++) {
            String req = "spam-" + i;
            keys.reserveUsage(spamKey, req, new BigDecimal("1.0"), "{}").block();
            keys.markUsageDispatched(spamKey, req).block();
            keys.releaseUsage(spamKey, req, false, "Client disconnected after dispatch").block();
            backdateReservation(spamKey, req, 30);
        }
        keys.reserveUsage(honestKey, "honest-0", new BigDecimal("1.0"), "{}").block();
        keys.markUsageDispatched(honestKey, "honest-0").block();
        keys.releaseUsage(honestKey, "honest-0", false, "Client disconnected after dispatch").block();
        backdateReservation(honestKey, "honest-0", 25);

        BillingProperties budgetProps = new BillingProperties();
        budgetProps.setAutoResolveMaxDailyCountPerUser(2);
        budgetProps.setAutoResolveMaxDailyCreditsPerUser(new BigDecimal("2.500000"));
        BillingMaintenanceService budgetMaintenance = new BillingMaintenanceService(
            db,
            tech.starryapi.admin.SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(),
            budgetProps
        );
        budgetMaintenance.autoResolveReviewsOnce().block();
        assertThat(reservationStatus(spamKey, "spam-0")).isEqualTo("RELEASED");
        assertThat(reservationStatus(spamKey, "spam-1")).isEqualTo("RELEASED");
        assertThat(reservationStatus(spamKey, "spam-2")).isEqualTo("REVIEW_REQUIRED");
        assertThat(reservationStatus(honestKey, "honest-0")).isEqualTo("RELEASED");
    }

    @Test void autoResolveSettleReservedModeChargesNonTieredSkipsTieredAndScopesFunctionPrivileges() {
        var user = user("10");
        var key = key(user, "BALANCE", "OpenAI");
        keys.reserveUsage(key, "aged-settle", new BigDecimal("0.75"), "{}").block();
        keys.markUsageDispatched(key, "aged-settle").block();
        keys.releaseUsage(key, "aged-settle", false, "Client disconnected after dispatch").block();
        backdateReservation(key, "aged-settle", 20);

        // Tiered hold must NEVER be blindly settled at worst-case cross-tier reserved_credits.
        keys.reserveUsage(key, "aged-tiered", new BigDecimal("1.25"), "{\"tierPlan\":{\"levels\":[{\"tierRef\":\"t1\",\"factor\":1.0}]}}").block();
        keys.markUsageDispatched(key, "aged-tiered").block();
        keys.releaseUsage(key, "aged-tiered", false, "Client disconnected after dispatch").block();
        backdateReservation(key, "aged-tiered", 20);

        BillingProperties props = new BillingProperties();
        props.setAutoResolveAction(BillingProperties.AutoResolveAction.SETTLE_RESERVED);
        BillingMaintenanceService maintenance = new BillingMaintenanceService(
            db,
            tech.starryapi.admin.SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(),
            props
        );
        assertThat(maintenance.autoResolveReviewsOnce().block()).isGreaterThanOrEqualTo(1);
        assertThat(reservationStatus(key, "aged-settle")).isEqualTo("SETTLED");
        assertThat(reservationStatus(key, "aged-tiered")).isEqualTo("REVIEW_REQUIRED");
        assertThat(balance(user)).isEqualByComparingTo("8.00");

        String sig = "starry_api.auto_resolve_billing_review(varchar,varchar,varchar,varchar,numeric,double precision,integer,numeric)";
        Boolean publicCanExec = db.sql("SELECT pg_catalog.has_function_privilege('public', :sig, 'EXECUTE') AS allowed")
            .bind("sig", sig).map((r, m) -> r.get("allowed", Boolean.class)).one().block();
        Boolean runtimeCanExec = db.sql("SELECT pg_catalog.has_function_privilege('starry_api_runtime', :sig, 'EXECUTE') AS allowed")
            .bind("sig", sig).map((r, m) -> r.get("allowed", Boolean.class)).one().block();
        assertThat(publicCanExec).isFalse();
        assertThat(runtimeCanExec).isTrue();
    }

    @Test void definitiveFailureReleasesDispatchedHoldWithoutReview() {
        // An upstream refusal that generated nothing (a 402 quota or balance refusal) arrives after dispatch.
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        keys.reserveUsage(key,"refused",BigDecimal.ONE,"{}").block(); keys.markUsageDispatched(key,"refused").block();
        keys.releaseUsage(key,"refused",true,"Request failed").block();
        assertThat(reservationStatus(key,"refused")).isEqualTo("RELEASED");
        assertThat(balance(user)).isEqualByComparingTo("10");
        keys.reserveUsage(key,"next",BigDecimal.ONE,"{}").block(); assertThat(balance(user)).isEqualByComparingTo("9");
    }

    @Test void quotaLimitIncludesInFlightReservations() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        db.sql("UPDATE api_keys SET credits_limit=1 WHERE key_id=:id").bind("id",key.keyId()).fetch().rowsUpdated().block();
        keys.reserveUsage(key,"held",new BigDecimal("0.75"),"{}").block();
        assertThatThrownBy(()->keys.reserveUsage(key,"over",new BigDecimal("0.5"),"{}").block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->keys.update(user,key.keyId(),new ApiKeyDtos.UpdateApiKeyRequest(null,null,null,null,"CODING_PLAN")).block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getStatus().value()).isEqualTo(409));
    }

    @Test void settlementCanTopUpOnlyTheSelectedSource() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        keys.reserveUsage(key,"topup",BigDecimal.ONE,"{}").block(); keys.accountUsage(key,"topup",new BigDecimal("2"),1,1).block();
        assertThat(balance(user)).isEqualByComparingTo("8");
        keys.reserveUsage(key,"short",BigDecimal.ONE,"{}").block();
        assertThatThrownBy(()->keys.accountUsage(key,"short",new BigDecimal("20"),1,1).block()).isInstanceOf(ApiException.class);
        assertThat(balance(user)).isEqualByComparingTo("7");
    }

    @Test void wrongProviderCannotUseCodingPlanOrFallbackToBalance() {
        var user=user("10"); var plan=plan("100","Anthropic"); subscriptions.grant(user.userId(),plan.planId(),user).block();
        var key=key(user,"CODING_PLAN","OpenAI");
        assertThatThrownBy(()->keys.reserveUsage(key,"scope",BigDecimal.ONE,"{}").block()).isInstanceOf(ApiException.class);
        assertThat(balance(user)).isEqualByComparingTo("10");
    }

    @Test void explicitEmptyProvidersClearsScopeAndInvalidUpdatesAreRejected() {
        var plan=plan("5","Anthropic");
        assertThat(plans.update(plan.planId(),new UpdateCodingPlanRequest(null,null,null,null,null,List.of(),null,null)).block().allowedProviders()).isEmpty();
        assertThatThrownBy(()->plans.update(plan.planId(),new UpdateCodingPlanRequest(" ",null,null,null,null,null,null,null))).isInstanceOf(ApiException.class);
    }

    @Test void cannotDeleteOrChangeSourceOfZeroCostPendingRequest() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        keys.reserveUsage(key,"free",BigDecimal.ZERO,"{}").block();
        assertThatThrownBy(()->keys.delete(user,key.keyId()).block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getCode()).isEqualTo("API_KEY_BILLING_BUSY"));
        keys.releaseUsage(key,"free",true,"unsent").block();
        keys.delete(user,key.keyId()).block();
    }

    @Test void revokedAdmittedSubscriptionStillSettlesAndCannotOverlapAdvancedTerm() {
        var user=user("10"); var plan=plan("5","OpenAI");
        var first=subscriptions.purchase(user,plan.planId(),plan.version(),"first").block().subscription();
        subscriptions.purchase(user,plan.planId(),plan.version(),"second").block();
        var key=key(user,"CODING_PLAN","OpenAI");
        keys.reserveUsage(key,"revoked-hold",BigDecimal.ONE,"{}").block();
        keys.markUsageDispatched(key,"revoked-hold").block();
        subscriptions.updateStatus(first.subscriptionId(),"REVOKED",user.userId(),"review").block();
        assertThatThrownBy(()->subscriptions.updateStatus(first.subscriptionId(),"ACTIVE",user.userId(),"restore").block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getCode()).isEqualTo("SUBSCRIPTION_TERM_OVERLAP"));
        keys.accountUsage(key,"revoked-hold",new BigDecimal("0.4"),1,1).block();
        var history=subscriptions.ledger(first.subscriptionId(),user.userId(),0).collectList().block();
        assertThat(history.stream().map(SubscriptionLedgerEntry::amount).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("4.6");
        assertThat(history.stream().map(SubscriptionLedgerEntry::reservedDelta).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("0");
    }

    @Test void expiredAdmittedHoldSettlesWithoutUsingNewSource() {
        var user=user("10"); var plan=plan("5","OpenAI");
        var sub=subscriptions.grant(user.userId(),plan.planId(),user).block();
        var key=key(user,"CODING_PLAN","OpenAI");
        keys.reserveUsage(key,"expires",BigDecimal.ONE,"{}").block();
        db.sql("UPDATE coding_plan_subscriptions SET starts_at=clock_timestamp()-interval '2 days', ends_at=clock_timestamp()-interval '1 day' WHERE subscription_id=:id")
            .bind("id",sub.subscriptionId()).fetch().rowsUpdated().block();
        assertThat(subscriptions.summary(user.userId(),"OpenAI").block().reservedCredits()).isEqualTo("1.000000");
        keys.accountUsage(key,"expires",new BigDecimal("0.5"),1,1).block();
        assertThat(subscriptions.summary(user.userId(),"OpenAI").block().availableCredits()).isEqualTo("0");
        assertThat(balance(user)).isEqualByComparingTo("10");
    }

    @Test void administrativeWaiverIsAuditedAndCannotBeRepeated() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        keys.reserveUsage(key,"review",BigDecimal.ONE,"{}").block(); keys.markUsageDispatched(key,"review").block();
        keys.releaseUsage(key,"review",false,"unknown").block();
        String hash=tech.starryapi.common.Hashing.sha256(key.keyId().length()+":"+key.keyId()+"review");
        var result=db.sql("SELECT starry_api.resolve_billing_review(:hash,:actor,'WAIVE','Confirmed no charge',0) AS result")
            .bind("hash",hash).bind("actor",user.userId()).map((r,m)->r.get("result",String.class)).one();
        assertThat(result.block()).isEqualTo("ACCOUNTED");
        assertThat(result.block()).isEqualTo("BILLING_REQUEST_FINISHED");
        assertThat(balance(user)).isEqualByComparingTo("10");
        assertThat(db.sql("SELECT count(*) AS n FROM billing_review_actions WHERE request_hash=:hash")
            .bind("hash",hash).map((r,m)->r.get("n",Long.class)).one().block()).isEqualTo(1);
    }

    @Test void missingReservationAndChangedSettlementAreRejected() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        assertThatThrownBy(()->keys.accountUsage(key,"absent",BigDecimal.ONE,1,1).block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getCode()).isEqualTo("BILLING_RESERVATION_REQUIRED"));
        keys.reserveUsage(key,"known",BigDecimal.ONE,"{}").block(); keys.accountUsage(key,"known",BigDecimal.ONE,1,1).block();
        assertThatThrownBy(()->keys.accountUsage(key,"known",new BigDecimal("2"),1,1).block())
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getCode()).isEqualTo("IDEMPOTENCY_CONFLICT"));
        assertThat(balance(user)).isEqualByComparingTo("9");
    }

    @Test void summariesAreOwnerAndProviderScopedAndLedgerIsPrivate() {
        var user=user("10"); var other=user("10");
        var sub=subscriptions.grant(user.userId(),plan("5","OpenAI").planId(),user).block();
        subscriptions.grant(user.userId(),plan("3","Anthropic").planId(),user).block();
        assertThat(subscriptions.summary(user.userId(),"").block().availableCredits()).isEqualTo("8.000000");
        assertThat(subscriptions.summary(user.userId(),"OpenAI").block().availableCredits()).isEqualTo("5.000000");
        assertThat(subscriptions.summary(other.userId(),"").block().activeCount()).isZero();
        assertThat(subscriptions.ledger(sub.subscriptionId(),other.userId(),0).collectList().block()).isEmpty();
    }

    @Test void keySourcePersistsAndCreditLimitCanBeExplicitlyCleared() {
        var user=user("10"); var key=key(user,"BALANCE","OpenAI");
        var capped=keys.update(user,key.keyId(),new ApiKeyDtos.UpdateApiKeyRequest(null,null,BigDecimal.ONE,null,"CODING_PLAN")).block();
        assertThat(capped.getBillingSource()).isEqualTo("CODING_PLAN");
        assertThat(capped.getCreditsLimit()).isEqualByComparingTo("1");
        var uncapped=keys.update(user,key.keyId(),new ApiKeyDtos.UpdateApiKeyRequest(null,null,null,null,null,true)).block();
        assertThat(uncapped.getCreditsLimit()).isNull();
        assertThat(uncapped.getBillingSource()).isEqualTo("CODING_PLAN");
    }

    private AdminPrincipal user(String balance) {
        String id=UUID.randomUUID().toString();
        db.sql("INSERT INTO admin_users(user_id,username,role,balance,password_hash,password_salt,enabled,first_login) VALUES(:id,:id,'USER',:balance,repeat('a',64),repeat('b',32),true,false)")
            .bind("id",id).bind("balance",new BigDecimal(balance)).fetch().rowsUpdated().block();
        return new AdminPrincipal(id,id,"USER",Instant.now().plusSeconds(3600),false);
    }
    private CodingPlanResponse plan(String quota,String provider) {
        return plans.create(new CreateCodingPlanRequest("Plan "+UUID.randomUUID(),null,BigDecimal.ONE,30,new BigDecimal(quota),List.of(provider),0)).block();
    }
    private ApiKeyPrincipal key(AdminPrincipal user,String source,String provider) {
        var created=keys.create(user,new ApiKeyDtos.CreateApiKeyRequest("Test",null,provider,source)).block();
        return new ApiKeyPrincipal(created.keyId(),user.userId(),"USER","Test",null,BigDecimal.ZERO,balance(user),provider,true,source);
    }
    private String reservationStatus(ApiKeyPrincipal key,String requestId) {
        String hash=tech.starryapi.common.Hashing.sha256(key.keyId().length()+":"+key.keyId()+requestId);
        return db.sql("SELECT status FROM billing_reservations WHERE request_hash=:hash").bind("hash",hash)
            .map((r,m)->r.get("status",String.class)).one().block();
    }
    private BigDecimal balance(AdminPrincipal user) {
        return db.sql("SELECT balance FROM admin_users WHERE user_id=:id").bind("id",user.userId())
            .map((r,m)->r.get("balance",BigDecimal.class)).one().block();
    }
    private void backdateReservation(ApiKeyPrincipal key, String requestId, int minutesAgo) {
        String hash = tech.starryapi.common.Hashing.sha256(key.keyId().length() + ":" + key.keyId() + requestId);
        db.sql("UPDATE billing_reservations SET updated_at = clock_timestamp() - make_interval(mins => :mins) WHERE request_hash = :hash")
            .bind("mins", minutesAgo).bind("hash", hash).fetch().rowsUpdated().block();
    }
}
