-- Fixed test IDs use the reserved elapsed-millisecond-zero range (1–131071).
-- PostgreSQL test fixture seed: a deterministic stub provider, model and agent
-- for automated tests. No runtime profile applies it; a real installation starts
-- from an empty catalog and the first-run guide.
-- Seed-owned rows use stable IDs and upserts so this profile can run on its own
-- or alongside other seed profiles without deleting rows users may reference.

-- Ensure this profile can run independently, before inserting account-owned rows.
insert into user_account (id, username, password_hash, role)
values (
    1,
    'kkstudio',
    '{pbkdf2}473d0449576a25f739f57765f5b5d4ddd346ec503ad602aeab8da49810d4c61f460d54a08e070b1552a60ccab0285830',
    'ADMIN'
)
on conflict (id) do nothing;

insert into provider (
    id, owner_user_id, name, description, kind, base_url, credential,
    model_call_timeout_millis, model_call_idle_timeout_millis, http_retry_status_codes,
    created_at, updated_at, version
) values (
    10,
    1,
    'stub', 'Deterministic stub provider for offline dev profile.',
    'openai', 'http://stub.local:8080/v1', 'stub-key',
    1800000, 120000, null,
    current_timestamp, current_timestamp, 0
)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    description = excluded.description,
    kind = excluded.kind,
    base_url = excluded.base_url,
    credential = excluded.credential,
    model_call_timeout_millis = excluded.model_call_timeout_millis,
    model_call_idle_timeout_millis = excluded.model_call_idle_timeout_millis,
    http_retry_status_codes = excluded.http_retry_status_codes,
    updated_at = current_timestamp;

insert into model (
    id, owner_user_id, name, kind, provider_id, upstream_model_id, description, config,
    created_at, updated_at, version
) values (
    11,
    1,
    'acceptance-stub', 'MODEL', 10,
    'acceptance-stub',
    'Local deterministic model for development and acceptance tests.',
    '{"limit":{"context":32768,"output":4096},"abilities":{"tools":true,"reasoning":false,"inputModalities":["TEXT"]},"pricing":{"base":{"input":"0","output":"0","cacheRead":"0","cacheWrite":"0","cacheWriteByTtl":{},"reasoning":"0"},"rules":[],"changes":[]},"defaultVariant":"default","variants":[{"id":"default","promptCacheRetention":"NONE"}]}',
    current_timestamp, current_timestamp, 0
)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    kind = excluded.kind,
    provider_id = excluded.provider_id,
    upstream_model_id = excluded.upstream_model_id,
    description = excluded.description,
    config = excluded.config,
    updated_at = current_timestamp;

insert into agent (
    id, owner_user_id, name, description, driver, default_model_id, system_prompt, variant,
    tools, use_project_skills, created_at, updated_at, version
) values (
    2,
    1,
    'default-assistant', 'Acceptance stub agent for local studio pages.',
    'builtin', 11,
    'You are the local acceptance stub assistant for kk-studio.',
    'default', '{}', false,
    current_timestamp, current_timestamp, 0
)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    description = excluded.description,
    driver = excluded.driver,
    default_model_id = excluded.default_model_id,
    system_prompt = excluded.system_prompt,
    variant = excluded.variant,
    tools = excluded.tools,
    use_project_skills = excluded.use_project_skills,
    updated_at = current_timestamp;

-- Harness execution state uses application-generated UUIDs and needs no sequence alignment.
