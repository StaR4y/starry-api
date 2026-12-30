-- The plugin audit records calls at the host's API boundary: a call an administrator makes to the plugin management API
-- (source MANAGEMENT) and a call a plugin makes to the host API (source PLUGIN). Before this, a row was an event of a
-- plugin's lifecycle; those rows stay as they are, as source LEGACY.
--
-- operation    the API that was called: an HTTP route ("POST /admin/plugins/{id}/actions/{action}") or an SDK method
-- target       what it was called on: a path without its query, a host without its path, a service type
-- status       the HTTP status of the answer, null when there was none
-- calls        how many identical calls the row stands for (frequent reads of a plugin are counted together), with their
--              total and longest duration, from first_at to occurred_at
-- call_id      shared by the row written before a management call runs, or while a call of a plugin is still running (outcome
--              REQUESTED), and the row with its result. Such a row is there once, also when it was sent twice because the
--              answer to the first time got lost
--
-- The defaults are constants, so adding the columns rewrites nothing. A row is never updated or deleted by the
-- application's role: it has SELECT and INSERT here, as before.
ALTER TABLE plugin_audit
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'LEGACY'
        CONSTRAINT ck_plugin_audit_source CHECK (source IN ('MANAGEMENT', 'PLUGIN', 'LEGACY')),
    ADD COLUMN call_id VARCHAR(36),
    ADD COLUMN actor_name VARCHAR(100) NOT NULL DEFAULT '',
    ADD COLUMN client_address VARCHAR(128) NOT NULL DEFAULT '',
    ADD COLUMN operation VARCHAR(200) NOT NULL DEFAULT '',
    ADD COLUMN target VARCHAR(500) NOT NULL DEFAULT '',
    ADD COLUMN status INTEGER,
    ADD COLUMN error_code VARCHAR(100) NOT NULL DEFAULT '',
    ADD COLUMN calls BIGINT NOT NULL DEFAULT 1 CONSTRAINT ck_plugin_audit_calls CHECK (calls > 0),
    ADD COLUMN duration_ms BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN max_duration_ms BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN first_at TIMESTAMPTZ;

-- The outcomes of the new rows are a closed set; the old rows have more (ENABLED, SENT, OPERATION_TIMEOUT ...).
ALTER TABLE plugin_audit
    ADD CONSTRAINT ck_plugin_audit_outcome CHECK (
        source = 'LEGACY' OR outcome IN ('REQUESTED', 'SUCCEEDED', 'DENIED', 'FAILED', 'TIMEOUT', 'CANCELLED')
    );

CREATE UNIQUE INDEX plugin_audit_call_idx ON plugin_audit (call_id, outcome) WHERE call_id IS NOT NULL;
