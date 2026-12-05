-- PostgreSQL e2e seed.
--
-- Seed-owned catalog rows are synchronized by stable IDs on every repeatable run.
-- base_url and credential are intentionally null; real values are injected via
-- environment when the e2e process actually authenticates.
-- This file must never contain real secrets.

-- Ensure this profile can run independently, before inserting account-owned rows.
insert into studio_user (id, username, password_hash, role)
values (
    '00000000-0000-0000-0000-000000000001',
    'kkstudio',
    '{pbkdf2}473d0449576a25f739f57765f5b5d4ddd346ec503ad602aeab8da49810d4c61f460d54a08e070b1552a60ccab0285830',
    'ADMIN'
)
on conflict (id) do nothing;

insert into provider (
    id, owner_user_id, name, description, provider_type, base_url, credential, config,
    created_at, updated_at, version
) values
    (md5('kkstudio:e2e:provider:minimax')::uuid, '00000000-0000-0000-0000-000000000001', 'minimax', 'MiniMax (OpenAI Responses).', 'openai_responses', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:openai')::uuid, '00000000-0000-0000-0000-000000000001', 'openai', 'OpenAI (OpenAI Responses).', 'openai_responses', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:xai')::uuid, '00000000-0000-0000-0000-000000000001', 'xai', 'xAI / Grok (OpenAI Responses).', 'openai_responses', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:deepseek')::uuid, '00000000-0000-0000-0000-000000000001', 'deepseek', 'DeepSeek (OpenAI Chat Completions).', 'openai', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:google')::uuid, '00000000-0000-0000-0000-000000000001', 'google', 'Google Gemini.', 'google', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:anthropic')::uuid, '00000000-0000-0000-0000-000000000001', 'anthropic', 'Anthropic.', 'anthropic', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:zai')::uuid, '00000000-0000-0000-0000-000000000001', 'zai', 'ZAI (OpenAI Chat Completions).', 'openai', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0),
    (md5('kkstudio:e2e:provider:minimax-anthropic')::uuid, '00000000-0000-0000-0000-000000000001', 'minimax-anthropic', 'MiniMax (Anthropic).', 'anthropic', null, null, '{"modelCallTimeoutMillis":1800000,"modelCallIdleTimeoutMillis":120000}', current_timestamp, current_timestamp, 0)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    description = excluded.description,
    provider_type = excluded.provider_type,
    base_url = excluded.base_url,
    credential = excluded.credential,
    config = excluded.config,
    updated_at = current_timestamp;

-- Effective Pi 0.82.1 model snapshot, with three target paid-real models reconciled
-- to Pi 0.85.1 (gemini-3.8-flash, MiniMax-M3, deepseek-v4.1-flash).
-- The openai/gpt-6-luna row targets the E2E OpenAI Responses proxy.
-- `minimax-responses` is mapped to provider `minimax`; all other provider names match.
-- `model_id` is the real upstream wire model identity (independent from the logical
-- `name`); the two MiniMax-M3 rows differ from their logical names.
-- Variants carry a prompt cache retention plus either normalized reasoning effort
-- or native thinking options where the provider requires them.
with model_seed (
    provider_name, name, model_id, description, context_window, max_output_tokens,
    input_modalities, default_variant, variants,
    input_price, output_price, cache_read_price, cache_write_price, reasoning_price
) as (
  values
    ('minimax', 'MiniMax-M2.7', 'MiniMax-M2.7', 'MiniMax-M2.7 (Responses)', 204800, 131072, '["TEXT"]'::jsonb, 'high', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 0.3, 1.2, 0.06, 0.375, 1.2),
    ('minimax', 'MiniMax-M3-Responses', 'MiniMax-M3', 'MiniMax-M3 (Responses)', 450000, 128000, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 0.3, 1.2, 0.06, 0, 1.2),
    ('minimax-anthropic', 'MiniMax-M3', 'claude-fable-5-dd-3M-xaMiniM', 'MiniMax-M3', 1048576, 512000, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"off","promptCacheRetention":"SHORT","protocolOptionsJson":"{\"thinking\":{\"type\":\"disabled\"}}"},{"id":"minimal","promptCacheRetention":"SHORT","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":2048,\"display\":\"summarized\"}}"},{"id":"low","promptCacheRetention":"SHORT","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":2048,\"display\":\"summarized\"}}"},{"id":"medium","promptCacheRetention":"SHORT","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":8192,\"display\":\"summarized\"}}"},{"id":"high","promptCacheRetention":"SHORT","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":16384,\"display\":\"summarized\"}}"}]'::jsonb, 0.3, 1.2, 0.06, 0, 1.2),
    ('openai', 'gpt-5.4', 'gpt-5.4', 'GPT-5.4', 272000, 128000, '["TEXT","IMAGE"]'::jsonb, 'xhigh', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 2.5, 15, 0.25, 0, 15),
    ('openai', 'gpt-5.5', 'gpt-5.5', 'GPT-5.5', 272000, 128000, '["TEXT","IMAGE"]'::jsonb, 'xhigh', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 5, 30, 0.5, 0, 30),
    ('openai', 'gpt-6-luna', 'gpt-6-luna', 'GPT-6 Luna', 272000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"xhigh","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"max","promptCacheRetention":"SHORT"}]'::jsonb, 0.2, 1.2, 0.02, 0.25, 1.2),
    ('openai', 'gpt-5.6-sol', 'gpt-5.6-sol', 'GPT-5.6 Sol', 272000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 5, 30, 0.5, 6.25, 30),
    ('openai', 'gpt-5.6-terra', 'gpt-5.6-terra', 'GPT-5.6 Terra', 272000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 2.5, 15, 0.25, 3.125, 15),
    ('xai', 'grok-4.5', 'grok-4.5', 'Grok 4.5', 500000, 500000, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 2, 6, 0.3, 0, 6),
    ('deepseek', 'deepseek-v4.1-flash', 'deepseek-v4.1-flash', 'DeepSeek V4.1 Flash', 1000000, 200000, '["TEXT"]'::jsonb, 'max', '[{"id":"off","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"disabled\"}}"},{"id":"low","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"low\"}"},{"id":"high","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"high\"}"},{"id":"max","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"high\"}"}]'::jsonb, 0.14, 0.28, 0.0028, 0, 0.28),
    ('deepseek', 'deepseek-v4-pro', 'deepseek-v4-pro', 'DeepSeek V4 Pro', 272000, 128000, '["TEXT"]'::jsonb, 'max', '[{"id":"off","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"disabled\"}}"},{"id":"high","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"high\"}"},{"id":"max","promptCacheRetention":"NONE","protocolOptionsJson":"{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"high\"}"}]'::jsonb, 0.435, 0.87, 0.003625, 0, 0.87),
    ('google', 'gemini-3.5-flash', 'gemini-3.5-flash', 'Gemini 3.5 Flash', 1048576, 65536, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"NONE"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"NONE"}]'::jsonb, 1.5, 9, 0.15, 0, 9),
    ('google', 'gemini-3.6-flash', 'gemini-3.6-flash', 'Gemini 3.6 Flash', 1048576, 65536, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"NONE"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"NONE"}]'::jsonb, 1.5, 7.5, 0.15, 0, 7.5),
    ('google', 'gemini-3.8-flash', 'gemini-3.8-flash', 'Gemini 3.8 Flash', 1048576, 65536, '["TEXT","IMAGE"]'::jsonb, 'minimal', '[{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"NONE"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"NONE"}]'::jsonb, 0.75, 3.75, 0.075, 0, 3.75),
    ('google', 'gemini-3.1-pro-preview', 'gemini-3.1-pro-preview', 'Gemini 3.1 Pro Preview', 1048576, 65536, '["TEXT","IMAGE"]'::jsonb, 'high', '[{"id":"low","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"NONE"}]'::jsonb, 2, 12, 0.2, 0, 12),
    ('anthropic', 'claude-sonnet-4-6', 'claude-sonnet-4-6', 'Claude Sonnet 4.6', 1000000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 3, 15, 0.3, 3.75, 0),
    ('anthropic', 'claude-opus-4-6', 'claude-opus-4-6', 'Claude Opus 4.6', 1000000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 5, 25, 0.5, 6.25, 0),
    ('anthropic', 'claude-sonnet-5', 'claude-sonnet-5', 'Claude Sonnet 5', 1000000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 2, 10, 0.2, 2.5, 0),
    ('anthropic', 'claude-opus-5', 'claude-opus-5', 'Claude Opus 5', 1000000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"SHORT"},{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 5, 25, 0.5, 6.25, 0),
    ('anthropic', 'claude-fable-5', 'claude-fable-5', 'Claude Fable 5', 1000000, 128000, '["TEXT","IMAGE"]'::jsonb, 'max', '[{"id":"minimal","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"SHORT"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"SHORT"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"xhigh","reasoningEffort":"high","promptCacheRetention":"SHORT"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"SHORT"}]'::jsonb, 10, 50, 1, 12.5, 0),
    ('zai', 'glm-5.2', 'glm-5.2', 'GLM-5.2', 200000, 128000, '["TEXT"]'::jsonb, 'max', '[{"id":"off","reasoningEffort":"off","promptCacheRetention":"NONE"},{"id":"low","reasoningEffort":"low","promptCacheRetention":"NONE"},{"id":"medium","reasoningEffort":"medium","promptCacheRetention":"NONE"},{"id":"high","reasoningEffort":"high","promptCacheRetention":"NONE"},{"id":"max","reasoningEffort":"high","promptCacheRetention":"NONE"}]'::jsonb, 0, 0, 0, 0, 0)
)
insert into model (
    id, owner_user_id, name, kind, provider_id, model_id, description, config,
    created_at, updated_at, version
)
select
    md5('kkstudio:e2e:model:' || name)::uuid,
    '00000000-0000-0000-0000-000000000001',
    name,
    'MODEL',
    (select id from provider where owner_user_id = '00000000-0000-0000-0000-000000000001' and name = provider_name),
    model_id,
    description,
    jsonb_build_object(
        'limit', jsonb_build_object(
            'context', context_window,
            'output', max_output_tokens
        ),
        'abilities', jsonb_build_object(
            'tools', true,
            'reasoning', true,
            'inputModalities', input_modalities
        ),
        'pricing', jsonb_build_object(
            'base', jsonb_build_object(
                'input', input_price::text,
                'output', output_price::text,
                'cacheRead', cache_read_price::text,
                'cacheWrite', cache_write_price::text,
                'cacheWriteByTtl', '{}'::jsonb,
                'reasoning', reasoning_price::text
            ),
            'rules', '[]'::jsonb,
            'changes', '[]'::jsonb
        ),
        'defaultVariant', default_variant,
        'variants', variants
    ),
    current_timestamp,
    current_timestamp,
    0
from model_seed
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    kind = excluded.kind,
    provider_id = excluded.provider_id,
    model_id = excluded.model_id,
    description = excluded.description,
    config = excluded.config,
    updated_at = current_timestamp;

insert into agent (
    id, owner_user_id, name, description, driver, default_model_id, system_prompt, config,
    created_at, updated_at, version
) values (
    md5('kkstudio:agent:default-assistant')::uuid,
    '00000000-0000-0000-0000-000000000001',
    'default-assistant', 'Default e2e assistant.', 'builtin',
    md5('kkstudio:e2e:model:MiniMax-M2.7')::uuid,
    '你是 kk-studio 的本地开发助手。',
    '{"tools":[],"skills":[],"variant":"high"}',
    current_timestamp, current_timestamp, 0
)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    description = excluded.description,
    driver = excluded.driver,
    default_model_id = excluded.default_model_id,
    system_prompt = excluded.system_prompt,
    config = excluded.config,
    updated_at = current_timestamp;

-- -----------------------------------------------------------------------------
-- Disposable e2e Environments.
-- Canonical UUIDs and the hashes of deterministic registration tokens are pre-seeded for
-- host (tool-e2e), reliability (docker-reliability), and distributed (distributed-a / distributed-b).
-- Repeatable migration must be re-runnable without deleting existing environments with FK/lease.
insert into environment (
    id, owner_user_id, name, note, registration_token_hash, daemon_config, created_at, updated_at, version
) values
    ('11111111-1111-1111-1111-111111111111'::uuid, '00000000-0000-0000-0000-000000000001', 'tool-e2e', null, encode(sha256('e2e-token-host-tool'::bytea), 'hex'), '{"studioUrl":"http://127.0.0.1:8080","bashExecutable":null,"lsp":null,"proxyUrl":null}'::jsonb, current_timestamp, current_timestamp, 0),
    ('22222222-2222-2222-2222-222222222222'::uuid, '00000000-0000-0000-0000-000000000001', 'docker-reliability', null, encode(sha256('e2e-token-reliability'::bytea), 'hex'), '{"studioUrl":"http://127.0.0.1:8080","bashExecutable":null,"lsp":null,"proxyUrl":null}'::jsonb, current_timestamp, current_timestamp, 0),
    ('33333333-3333-3333-3333-333333333333'::uuid, '00000000-0000-0000-0000-000000000001', 'distributed-a', null, encode(sha256('e2e-token-dist-a'::bytea), 'hex'), '{"studioUrl":"http://127.0.0.1:8080","bashExecutable":null,"lsp":null,"proxyUrl":null}'::jsonb, current_timestamp, current_timestamp, 0),
    ('44444444-4444-4444-4444-444444444444'::uuid, '00000000-0000-0000-0000-000000000001', 'distributed-b', null, encode(sha256('e2e-token-dist-b'::bytea), 'hex'), '{"studioUrl":"http://127.0.0.1:8080","bashExecutable":null,"lsp":null,"proxyUrl":null}'::jsonb, current_timestamp, current_timestamp, 0),
    ('55555555-5555-5555-5555-555555555555'::uuid, '00000000-0000-0000-0000-000000000001', 'distributed-c', null, encode(sha256('e2e-token-dist-c'::bytea), 'hex'), '{"studioUrl":"http://127.0.0.1:8080","bashExecutable":null,"lsp":null,"proxyUrl":null}'::jsonb, current_timestamp, current_timestamp, 0)
on conflict (id) do update set
    owner_user_id = excluded.owner_user_id,
    name = excluded.name,
    note = excluded.note,
    registration_token_hash = excluded.registration_token_hash,
    daemon_config = excluded.daemon_config,
    updated_at = current_timestamp;

-- Harness execution state uses application-generated UUIDs and needs no sequence alignment.

-- -----------------------------------------------------------------------------
-- E2E Tool 权限语义：只在 e2e 数据库生效的 system_setting 覆盖。
--
-- V1 默认行（id=1）是 write/edit/shell 各 `* -> ask`，read 保持不限制（生产默认）。e2e 验收要求
-- read 也进入审批，因此本 seed 把 tool.permission 覆盖为 read/write/edit/shell 各 `* -> ask`。这是
-- e2e 的唯一权限事实来源；其余字段继续直接继承 V1 默认聚合，避免 seed 复制整份配置。
update system_setting
set config = jsonb_set(
    config,
    '{tool,permission}',
    '{"shell":[{"action":"ask","pattern":"*"}],"edit":[{"action":"ask","pattern":"*"}],"read":[{"action":"ask","pattern":"*"}],"write":[{"action":"ask","pattern":"*"}]}'::jsonb
)
where id = 1;
