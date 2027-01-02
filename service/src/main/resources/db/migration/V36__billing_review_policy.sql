-- Narrow BILLING_REVIEW_REQUIRED user lockout so normal client disconnects do not freeze a user's
-- entire account while their worst-case reserved_credits are already held, prevent concurrent lease
-- recovery from clobbering existing REVIEW_REQUIRED holds, and add an atomic TOCTOU-safe function
-- for scheduled auto-resolution of aged uncertain review holds with per-user rolling 24h waiver caps.

CREATE INDEX idx_billing_review_auto_resolve
    ON billing_reservations (updated_at, request_hash)
    WHERE status = 'REVIEW_REQUIRED' AND actual_credits IS NULL;

CREATE INDEX idx_billing_review_actions_request_hash
    ON billing_review_actions (request_hash);

CREATE INDEX idx_billing_review_actions_actor_waive
    ON billing_review_actions (actor_id, created_at DESC)
    WHERE action = 'WAIVE';

CREATE OR REPLACE FUNCTION starry_api.reserve_api_usage(
    p_key VARCHAR, p_hash VARCHAR, p_request VARCHAR, p_credits NUMERIC, p_pricing JSONB
) RETURNS TEXT LANGUAGE plpgsql SET search_path = pg_catalog, starry_api, pg_temp AS $$
DECLARE
    owner admin_users%ROWTYPE; k api_keys%ROWTYPE; existing billing_reservations%ROWTYPE;
    sub coding_plan_subscriptions%ROWTYPE; amount NUMERIC(20,6); remaining NUMERIC(20,6);
    available NUMERIC(20,6); eligibility_at TIMESTAMPTZ; uid VARCHAR(64);
    frozen NUMERIC(20,6);
    deficit_reviews BIGINT := 0; uncertain_reviews BIGINT := 0;
BEGIN
    IF p_credits IS NULL OR p_credits = 'NaN'::numeric OR p_credits < 0 OR p_credits > 99999999999999.999999 THEN
        RETURN 'BILLING_AMOUNT_INVALID';
    END IF;
    frozen := ceil(p_credits * 1000000) / 1000000;
    SELECT user_id INTO uid FROM api_keys WHERE key_id = p_key;
    SELECT * INTO owner FROM admin_users WHERE user_id = uid FOR UPDATE;
    IF NOT FOUND THEN RETURN 'OWNER_NOT_FOUND'; END IF;
    SELECT * INTO k FROM api_keys WHERE key_id = p_key FOR UPDATE;
    IF NOT FOUND THEN RETURN 'KEY_NOT_FOUND'; END IF;
    SELECT * INTO existing FROM billing_reservations WHERE request_hash = p_hash FOR UPDATE;
    IF FOUND THEN
        IF existing.key_id <> p_key OR existing.request_id <> p_request THEN RETURN 'IDEMPOTENCY_CONFLICT'; END IF;
        IF existing.status IN ('RESERVED', 'DISPATCHED') THEN RETURN 'RESERVED'; END IF;
        RETURN 'BILLING_REQUEST_FINISHED';
    END IF;
    IF NOT k.enabled THEN RETURN 'KEY_DISABLED'; END IF;
    IF NOT owner.enabled THEN RETURN 'OWNER_DISABLED'; END IF;

    -- Block immediately on any uncovered deficit (actual_credits IS NOT NULL, i.e. actual usage exceeded
    -- reserved + available funds). Collateralized uncertain holds (actual_credits IS NULL, e.g. client
    -- disconnect after dispatch) already keep their worst-case reserved_credits frozen, so they only block
    -- once a user accumulates too many concurrent unresolved holds (anti-abuse safety cap).
    SELECT
        count(*) FILTER (WHERE actual_credits IS NOT NULL),
        count(*) FILTER (WHERE actual_credits IS NULL)
    INTO deficit_reviews, uncertain_reviews
    FROM billing_reservations
    WHERE user_id = uid AND status = 'REVIEW_REQUIRED';
    IF deficit_reviews > 0 OR uncertain_reviews >= 5 THEN
        RETURN 'BILLING_REVIEW_REQUIRED';
    END IF;

    IF k.credits_limit IS NOT NULL AND k.total_credits + k.reserved_credits + frozen > k.credits_limit THEN
        RETURN 'CREDITS_LIMIT_EXCEEDED';
    END IF;
    IF owner.role = 'USER' AND k.billing_source = 'BALANCE' AND owner.balance < frozen THEN
        RETURN 'INSUFFICIENT_BALANCE';
    END IF;
    IF owner.role = 'USER' AND k.billing_source = 'CODING_PLAN' THEN
        PERFORM advance_coding_plan_terms(uid);
        eligibility_at := clock_timestamp();
        SELECT coalesce(sum(s.quota_credits - s.used_credits - s.reserved_credits), 0) INTO available
        FROM coding_plan_subscriptions s JOIN coding_plan_versions v ON v.plan_id = s.plan_id AND v.version = s.plan_version
        WHERE s.user_id = uid AND s.status = 'ACTIVE' AND s.starts_at <= eligibility_at AND s.ends_at > eligibility_at
            AND (v.allowed_providers IS NULL OR v.allowed_providers @> jsonb_build_array(k.model_provider));
        IF available < frozen OR available <= 0 THEN RETURN 'CODING_PLAN_QUOTA_EXCEEDED'; END IF;
    END IF;
    INSERT INTO billing_reservations(request_hash, request_id, key_id, user_id, billing_source, charge_user,
        model_provider, status, reserved_credits, expires_at, pricing)
    VALUES (p_hash, p_request, p_key, uid, k.billing_source, owner.role = 'USER', k.model_provider, 'RESERVED',
        frozen, clock_timestamp() + interval '15 minutes', coalesce(p_pricing, '{}'));
    IF owner.role = 'USER' AND k.billing_source = 'BALANCE' AND frozen > 0 THEN
        UPDATE admin_users SET balance = balance - frozen WHERE user_id = uid;
        INSERT INTO balance_ledger(transaction_id, user_id, entry_type, amount, balance_before, balance_after,
            reference_type, reference_id, idempotency_key)
        VALUES (replace(gen_random_uuid()::text, '-', ''), uid, 'API_USAGE_RESERVE', -frozen, owner.balance,
            owner.balance - frozen, 'API_REQUEST', p_request, 'billing-reserve:' || p_hash);
    ELSIF owner.role = 'USER' AND k.billing_source = 'CODING_PLAN' THEN
        remaining := frozen;
        FOR sub IN SELECT s.* FROM coding_plan_subscriptions s JOIN coding_plan_versions v
            ON v.plan_id = s.plan_id AND v.version = s.plan_version
            WHERE s.user_id = uid AND s.status = 'ACTIVE' AND s.starts_at <= eligibility_at AND s.ends_at > eligibility_at
                AND s.quota_credits > s.used_credits + s.reserved_credits
                AND (v.allowed_providers IS NULL OR v.allowed_providers @> jsonb_build_array(k.model_provider))
            ORDER BY s.ends_at, s.subscription_id FOR UPDATE OF s
        LOOP
            EXIT WHEN remaining <= 0;
            amount := least(remaining, sub.quota_credits - sub.used_credits - sub.reserved_credits);
            INSERT INTO billing_reservation_allocations(request_hash, subscription_id, reserved_credits)
            VALUES(p_hash, sub.subscription_id, amount);
            UPDATE coding_plan_subscriptions SET reserved_credits = reserved_credits + amount WHERE subscription_id = sub.subscription_id;
            INSERT INTO subscription_ledger(subscription_id, entry_type, reserved_delta, reference_id)
            VALUES (sub.subscription_id, 'RESERVE', amount, p_hash);
            remaining := remaining - amount;
        END LOOP;
        IF remaining <> 0 THEN RAISE EXCEPTION 'BILLING_ALLOCATION_INCOMPLETE'; END IF;
    END IF;
    UPDATE api_keys SET reserved_credits = reserved_credits + frozen WHERE key_id = p_key;
    RETURN 'RESERVED';
END $$;

-- Preserve existing REVIEW_REQUIRED reason and updated_at when a duplicate or stale non-definitive
-- release arrives (for example, lease recovery racing a client disconnect or uncovered deficit).
CREATE OR REPLACE FUNCTION starry_api.release_api_reservation(
    p_hash VARCHAR, p_definitive BOOLEAN, p_reason VARCHAR
) RETURNS TEXT LANGUAGE plpgsql SET search_path = pg_catalog, starry_api, pg_temp AS $$
DECLARE r billing_reservations%ROWTYPE; owner admin_users%ROWTYPE; allocation RECORD; uid VARCHAR(64); kid VARCHAR(64);
BEGIN
    SELECT user_id, key_id INTO uid, kid FROM billing_reservations WHERE request_hash = p_hash;
    IF NOT FOUND THEN RETURN 'RELEASED'; END IF;
    SELECT * INTO owner FROM admin_users WHERE user_id = uid FOR UPDATE;
    PERFORM 1 FROM api_keys WHERE key_id = kid FOR UPDATE;
    SELECT * INTO r FROM billing_reservations WHERE request_hash = p_hash FOR UPDATE;
    IF r.status IN ('SETTLED', 'RELEASED') THEN RETURN r.status; END IF;
    IF r.status = 'REVIEW_REQUIRED' AND (NOT coalesce(p_definitive, FALSE) OR r.actual_credits IS NOT NULL) THEN
        RETURN 'BILLING_REVIEW_REQUIRED';
    END IF;
    IF r.actual_credits IS NOT NULL OR (r.status <> 'RESERVED' AND NOT coalesce(p_definitive, FALSE)) THEN
        UPDATE billing_reservations SET status = 'REVIEW_REQUIRED', reason = left(p_reason, 512), updated_at = clock_timestamp()
        WHERE request_hash = p_hash;
        RETURN 'BILLING_REVIEW_REQUIRED';
    END IF;
    IF r.charge_user AND r.billing_source = 'BALANCE' AND r.reserved_credits > 0 THEN
        UPDATE admin_users SET balance = balance + r.reserved_credits WHERE user_id = uid;
        INSERT INTO balance_ledger(transaction_id, user_id, entry_type, amount, balance_before, balance_after,
            reference_type, reference_id, idempotency_key)
        VALUES (replace(gen_random_uuid()::text, '-', ''), uid, 'API_USAGE_RELEASE', r.reserved_credits, owner.balance,
            owner.balance + r.reserved_credits, 'API_REQUEST', r.request_id, 'billing-release:' || p_hash);
    ELSIF r.charge_user AND r.billing_source = 'CODING_PLAN' THEN
        FOR allocation IN SELECT a.* FROM billing_reservation_allocations a
            JOIN coding_plan_subscriptions s USING(subscription_id)
            WHERE a.request_hash = p_hash ORDER BY s.ends_at, a.subscription_id FOR UPDATE OF s
        LOOP
            UPDATE coding_plan_subscriptions SET reserved_credits = reserved_credits - allocation.reserved_credits
            WHERE subscription_id = allocation.subscription_id;
            INSERT INTO subscription_ledger(subscription_id, entry_type, reserved_delta, reference_id, reason)
            VALUES (allocation.subscription_id, 'RELEASE', -allocation.reserved_credits, p_hash, left(p_reason, 512));
        END LOOP;
    END IF;
    UPDATE api_keys SET reserved_credits = reserved_credits - r.reserved_credits WHERE key_id = kid;
    UPDATE billing_reservations SET status = 'RELEASED', reason = left(p_reason, 512), updated_at = clock_timestamp()
    WHERE request_hash = p_hash;
    RETURN 'RELEASED';
END $$;

-- Harden NULL / NaN / actor-length parameter validation in manual admin resolution while keeping
-- its existing SETTLE/WAIVE contract intact.
CREATE OR REPLACE FUNCTION starry_api.resolve_billing_review(
    p_hash VARCHAR, p_actor VARCHAR, p_action VARCHAR, p_reason VARCHAR, p_credits NUMERIC
) RETURNS TEXT LANGUAGE plpgsql SET search_path = pg_catalog, starry_api, pg_temp AS $$
DECLARE r billing_reservations%ROWTYPE; result TEXT;
BEGIN
    IF p_hash IS NULL OR btrim(p_hash) = ''
        OR p_action IS NULL OR p_action NOT IN ('SETTLE', 'WAIVE')
        OR p_actor IS NULL OR btrim(p_actor) = '' OR char_length(p_actor) > 64
        OR p_reason IS NULL OR btrim(p_reason) = '' THEN
        RETURN 'BILLING_REVIEW_INVALID';
    END IF;
    IF p_action = 'WAIVE' THEN
        p_credits := 0;
    END IF;
    IF p_credits IS NULL OR p_credits = 'NaN'::numeric OR p_credits < 0 OR p_credits > 99999999999999.999999 THEN
        RETURN 'BILLING_AMOUNT_INVALID';
    END IF;
    SELECT * INTO r FROM billing_reservations WHERE request_hash = p_hash;
    IF NOT FOUND THEN RETURN 'BILLING_RESERVATION_REQUIRED'; END IF;
    PERFORM 1 FROM admin_users WHERE user_id = r.user_id FOR UPDATE;
    PERFORM 1 FROM api_keys WHERE key_id = r.key_id FOR UPDATE;
    SELECT * INTO r FROM billing_reservations WHERE request_hash = p_hash FOR UPDATE;
    IF r.status <> 'REVIEW_REQUIRED' THEN RETURN 'BILLING_REQUEST_FINISHED'; END IF;
    UPDATE billing_reservations SET actual_credits = NULL WHERE request_hash = p_hash;
    result := settle_api_usage(p_hash, p_credits, coalesce(r.input_tokens, 0), coalesce(r.output_tokens, 0));
    INSERT INTO billing_review_actions(request_hash, actor_id, action, reason, original_credits, resolved_credits)
    VALUES (p_hash, p_actor, p_action, left(p_reason, 512), r.actual_credits, p_credits);
    RETURN result;
END $$;

-- Atomically auto-resolves a single aged uncertain REVIEW_REQUIRED hold under canonical lock order
-- (owner -> key -> reservation -> coding_plan_subscriptions).
-- - Re-checks status, actual_credits IS NULL, reserved_credits cap, and age inside the lock so a
--   concurrent late settlement that turned the row into a deficit is never auto-waived.
-- - For WAIVE: enforces a rolling 24h per-user auto-waive count and credit budget under the owner lock,
--   releases funds/quota cleanly with status = 'RELEASED' (avoiding phantom api_usage_events and
--   total_requests inflation), and records an immutable billing_review_actions audit row.
-- - For SETTLE: skips tiered holds whose reserved_credits represents a worst-case cross-tier upper bound
--   so tiered requests are never silently overcharged at the wrong tier factor.
CREATE FUNCTION starry_api.auto_resolve_billing_review(
    p_hash VARCHAR,
    p_actor VARCHAR,
    p_action VARCHAR,
    p_reason VARCHAR,
    p_max_reserved NUMERIC,
    p_min_age_seconds DOUBLE PRECISION,
    p_max_daily_waive_count INTEGER,
    p_max_daily_waive_credits NUMERIC
) RETURNS TEXT LANGUAGE plpgsql SET search_path = pg_catalog, starry_api, pg_temp AS $$
DECLARE
    r billing_reservations%ROWTYPE;
    owner admin_users%ROWTYPE;
    allocation RECORD;
    waived_count_24h BIGINT := 0;
    waived_credits_24h NUMERIC(20,6) := 0;
BEGIN
    IF p_hash IS NULL OR btrim(p_hash) = ''
        OR p_action IS NULL OR p_action NOT IN ('SETTLE', 'WAIVE')
        OR p_actor IS NULL OR btrim(p_actor) = '' OR char_length(p_actor) > 64
        OR p_reason IS NULL OR btrim(p_reason) = ''
        OR p_max_reserved IS NULL OR p_max_reserved = 'NaN'::numeric OR p_max_reserved < 0 OR p_max_reserved > 99999999999999.999999
        OR p_min_age_seconds IS NULL OR p_min_age_seconds = 'NaN'::double precision OR p_min_age_seconds < 0 OR p_min_age_seconds > 315360000
        OR p_max_daily_waive_count IS NULL OR p_max_daily_waive_count < 0
        OR p_max_daily_waive_credits IS NULL OR p_max_daily_waive_credits = 'NaN'::numeric OR p_max_daily_waive_credits < 0 OR p_max_daily_waive_credits > 99999999999999.999999 THEN
        RETURN 'BILLING_REVIEW_INVALID';
    END IF;
    SELECT * INTO r FROM billing_reservations WHERE request_hash = p_hash;
    IF NOT FOUND THEN RETURN 'BILLING_RESERVATION_REQUIRED'; END IF;
    SELECT * INTO owner FROM admin_users WHERE user_id = r.user_id FOR UPDATE;
    IF NOT FOUND THEN RETURN 'OWNER_NOT_FOUND'; END IF;
    PERFORM 1 FROM api_keys WHERE key_id = r.key_id FOR UPDATE;
    SELECT * INTO r FROM billing_reservations WHERE request_hash = p_hash FOR UPDATE;
    IF r.status <> 'REVIEW_REQUIRED' THEN RETURN 'BILLING_REQUEST_FINISHED'; END IF;
    IF r.actual_credits IS NOT NULL THEN RETURN 'BILLING_REVIEW_SKIPPED'; END IF;
    IF r.reserved_credits > p_max_reserved THEN RETURN 'BILLING_REVIEW_SKIPPED'; END IF;
    IF r.updated_at > clock_timestamp() - make_interval(secs => p_min_age_seconds) THEN
        RETURN 'BILLING_REVIEW_SKIPPED';
    END IF;

    IF p_action = 'WAIVE' THEN
        SELECT COUNT(*)::BIGINT, COALESCE(SUM(br.reserved_credits), 0)
        INTO waived_count_24h, waived_credits_24h
        FROM billing_review_actions a
        JOIN billing_reservations br ON br.request_hash = a.request_hash
        WHERE a.actor_id = p_actor
          AND a.action = 'WAIVE'
          AND a.created_at >= clock_timestamp() - interval '24 hours'
          AND br.user_id = r.user_id;
        IF waived_count_24h >= p_max_daily_waive_count
            OR waived_credits_24h + r.reserved_credits > p_max_daily_waive_credits THEN
            RETURN 'BILLING_REVIEW_SKIPPED';
        END IF;

        IF r.charge_user AND r.billing_source = 'BALANCE' AND r.reserved_credits > 0 THEN
            UPDATE admin_users SET balance = balance + r.reserved_credits WHERE user_id = r.user_id;
            INSERT INTO balance_ledger(transaction_id, user_id, entry_type, amount, balance_before, balance_after,
                reference_type, reference_id, idempotency_key)
            VALUES (replace(gen_random_uuid()::text, '-', ''), r.user_id, 'API_USAGE_RELEASE', r.reserved_credits,
                owner.balance, owner.balance + r.reserved_credits, 'API_REQUEST', r.request_id, 'billing-release:' || p_hash);
        ELSIF r.charge_user AND r.billing_source = 'CODING_PLAN' THEN
            FOR allocation IN SELECT a.* FROM billing_reservation_allocations a
                JOIN coding_plan_subscriptions s USING(subscription_id)
                WHERE a.request_hash = p_hash
                ORDER BY s.ends_at, a.subscription_id FOR UPDATE OF s
            LOOP
                UPDATE coding_plan_subscriptions
                SET reserved_credits = reserved_credits - allocation.reserved_credits
                WHERE subscription_id = allocation.subscription_id;
                INSERT INTO subscription_ledger(subscription_id, entry_type, reserved_delta, reference_id, actor_id, reason)
                VALUES (allocation.subscription_id, 'RELEASE', -allocation.reserved_credits, p_hash, p_actor, left(p_reason, 512));
            END LOOP;
            PERFORM advance_coding_plan_terms(r.user_id);
        END IF;

        UPDATE api_keys SET reserved_credits = reserved_credits - r.reserved_credits WHERE key_id = r.key_id;
        UPDATE billing_reservations SET status = 'RELEASED', reason = left(p_reason, 512), updated_at = clock_timestamp()
        WHERE request_hash = p_hash;
        INSERT INTO billing_review_actions(request_hash, actor_id, action, reason, original_credits, resolved_credits)
        VALUES (p_hash, p_actor, 'WAIVE', left(p_reason, 512), NULL, 0);
        RETURN 'RELEASED';
    END IF;

    -- SETTLE_RESERVED mode: never auto-settle a tiered request at its worst-case cross-tier reservation.
    IF r.served_tier_ref IS NOT NULL
        OR r.last_dispatched_tier_ref IS NOT NULL
        OR jsonb_typeof(r.pricing -> 'tierPlan') = 'object' THEN
        RETURN 'BILLING_REVIEW_SKIPPED';
    END IF;
    RETURN starry_api.resolve_billing_review(p_hash, p_actor, 'SETTLE', p_reason, r.reserved_credits);
END $$;

REVOKE ALL ON FUNCTION starry_api.reserve_api_usage(VARCHAR, VARCHAR, VARCHAR, NUMERIC, JSONB) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION starry_api.reserve_api_usage(VARCHAR, VARCHAR, VARCHAR, NUMERIC, JSONB) TO starry_api_runtime;
REVOKE ALL ON FUNCTION starry_api.release_api_reservation(VARCHAR, BOOLEAN, VARCHAR) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION starry_api.release_api_reservation(VARCHAR, BOOLEAN, VARCHAR) TO starry_api_runtime;
REVOKE ALL ON FUNCTION starry_api.resolve_billing_review(VARCHAR, VARCHAR, VARCHAR, VARCHAR, NUMERIC) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION starry_api.resolve_billing_review(VARCHAR, VARCHAR, VARCHAR, VARCHAR, NUMERIC) TO starry_api_runtime;
REVOKE ALL ON FUNCTION starry_api.auto_resolve_billing_review(VARCHAR, VARCHAR, VARCHAR, VARCHAR, NUMERIC, DOUBLE PRECISION, INTEGER, NUMERIC) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION starry_api.auto_resolve_billing_review(VARCHAR, VARCHAR, VARCHAR, VARCHAR, NUMERIC, DOUBLE PRECISION, INTEGER, NUMERIC) TO starry_api_runtime;
