-- Optional per-API-key allowlist of specific model IDs within the key's model_provider (JSON string array).
-- NULL means all enabled models of the key's model_provider are allowed.
ALTER TABLE api_keys
    ADD COLUMN allowed_models TEXT,
    ADD CONSTRAINT ck_api_keys_allowed_models_json_array
        CHECK (allowed_models IS NULL OR left(btrim(allowed_models), 1) = '[');
