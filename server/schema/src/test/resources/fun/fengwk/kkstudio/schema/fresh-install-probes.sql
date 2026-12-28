-- PostgreSQL 17 contract probes for the fresh-install V1 target.
-- Run only in the isolated database owned by FreshInstallSchemaContractTest.
begin;

create function pg_temp.uid(n integer) returns uuid language sql immutable as $$
    select lpad(to_hex(n), 32, '0')::uuid
$$;
create function pg_temp.assert_true(label text, result boolean) returns void language plpgsql as $$
begin
    if result is distinct from true then
        raise exception 'assertion failed: %', label;
    end if;
end
$$;
create function pg_temp.rejects(label text, statement text, wanted_state text,
    wanted_constraint text default null) returns void language plpgsql as $$
declare
    got_state text;
    got_constraint text;
begin
    begin
        execute statement;
        -- Also force deferred unique/FK constraints to reject inside this probe.
        set constraints all immediate;
    exception when others then
        get stacked diagnostics got_state = returned_sqlstate,
            got_constraint = constraint_name;
    end;
    if got_state is distinct from wanted_state then
        raise exception '%: expected SQLSTATE %, got %', label, wanted_state,
            coalesce(got_state, 'success');
    end if;
    if wanted_constraint is not null and got_constraint is distinct from wanted_constraint then
        raise exception '%: expected constraint %, got %', label, wanted_constraint,
            coalesce(got_constraint, 'none');
    end if;
end
$$;

-- The target inventory is exact; omit Flyway's history table from public.
select pg_temp.assert_true('exact V1 public table inventory',
    (select array_agg(tablename::text order by tablename::text collate "C") = array[
        'agent', 'agent_skill', 'agent_subagent', 'builtin_model_invocation',
        'chat_space', 'chat_space_agent', 'chat_space_delegation', 'chat_space_environment', 'chat_space_group',
        'chat_space_member', 'chat_space_merge', 'chat_space_schedule', 'chat_space_schedule_creation',
        'chat_space_schedule_run', 'chat_space_session', 'chat_space_thread_operation', 'chat_space_thread_workspace',
        'cluster_node', 'durable_work', 'environment',
        'environment_connection', 'harness_control_authorization', 'harness_entry', 'harness_env_operation_exit', 'harness_execution_exit',
        'harness_session', 'harness_shell_job', 'harness_thread', 'harness_thread_command',
        'harness_thread_join', 'harness_thread_stop_receipt', 'harness_tool_invocation',
        'local_execution', 'local_subagent', 'local_subagent_item', 'local_thread_binding',
        'login_session', 'model',
        'model_group_cooldown', 'model_group_member', 'plugin_auth_attempt',
        'plugin_configuration', 'plugin_credential', 'provider', 'realtime_subscription',
        'session_blob_ref', 'skill', 'skill_repository', 'storage_blob', 'storage_image_model_view',
        'storage_object_cleanup', 'storage_upload', 'studio_user', 'system_identity', 'system_setting', 'temp_upload', 'temp_upload_archive',
        'workspace_checkpoint'
    ]::text[] from pg_tables where schemaname = 'public'
        and tablename::text <> 'flyway_schema_history'));

select pg_temp.assert_true('public table comments' || coalesce(': missing ' ||
    string_agg(c.relname, ', ' order by c.relname), ''), count(*) = 0)
from pg_class c join pg_namespace n on n.oid = c.relnamespace
where n.nspname = 'public' and c.relkind in ('r', 'p')
  and c.relname <> 'flyway_schema_history'
  and nullif(btrim(obj_description(c.oid, 'pg_class')), '') is null;

select pg_temp.assert_true('Entry path counters are non-null integers',
    (select count(*) = 2 and bool_and(data_type = 'integer' and is_nullable = 'NO')
     from information_schema.columns
     where table_schema = 'public' and table_name = 'harness_entry'
       and column_name in ('path_turn_count', 'path_tool_call_count')));

-- Match the leading expression, lookup order and partial predicates used by authorization attribution.
select pg_temp.assert_true('turn authorization reference and turn outcome partial indexes',
    (select count(*) = 4 and bool_and(i.indisvalid and
        pg_get_expr(i.indpred, i.indrelid) = expected.predicate and
        (select array_agg(pg_get_indexdef(i.indexrelid, key_no, true) order by key_no)
         from generate_series(1, i.indnkeyatts) key_no) = expected.keys and
        (i.indnkeyatts <> 3 or (i.indoption[2] & 1) = 1))
     from (values
        ('idx_harness_entry_control_authorization'::regclass, 'harness_entry'::regclass,
            '(((kind)::text = ANY ((ARRAY[''TURN_START''::character varying, ''COMPACTION_START''::character varying, ''NATIVE_LAUNCH''::character varying, ''NATIVE_TERMINAL''::character varying])::text[])) AND ((payload ->> ''identity''::text) IS NOT NULL))',
            array['((payload ->> ''identity''::text)::uuid)']),
        ('idx_harness_entry_turn_end_start'::regclass, 'harness_entry'::regclass,
            '((kind)::text = ''TURN_END''::text)',
            array['(payload #>> ''{turnStartEntryId}''::text[])', 'session_id']),
        ('idx_harness_entry_compaction_end_start'::regclass, 'harness_entry'::regclass,
            '((kind)::text = ''COMPACTION_END''::text)',
            array['(payload #>> ''{compactionStartEntryId}''::text[])', 'session_id']),
        ('idx_harness_thread_command_control_authorization'::regclass, 'harness_thread_command'::regclass,
            '((applied_entry_id IS NULL) AND (cancelled_at IS NULL) AND ((payload ->> ''identity''::text) IS NOT NULL))',
            array['((payload ->> ''identity''::text)::uuid)'])
     ) expected(index_id, table_id, predicate, keys)
     join pg_index i on i.indexrelid = expected.index_id and i.indrelid = expected.table_id));

select pg_temp.assert_true('pending parent join and open local turn partial indexes',
    (select count(*) = 2 and bool_and(i.indisvalid and
        pg_get_expr(i.indpred, i.indrelid) = expected.predicate and
        (select array_agg(pg_get_indexdef(i.indexrelid, key_no, true) order by key_no)
         from generate_series(1, i.indnkeyatts) key_no) = expected.keys)
     from (values
        ('idx_harness_thread_join_parent_pending'::regclass, 'harness_thread_join'::regclass,
            '(terminal_entry_id IS NULL)',
            array['parent_thread_id']),
        ('idx_local_execution_thread_open'::regclass, 'local_execution'::regclass,
            '(terminal_status IS NULL)', array['thread_id'])
     ) expected(index_id, table_id, predicate, keys)
     join pg_index i on i.indexrelid = expected.index_id and i.indrelid = expected.table_id));

-- Revocation and reconciliation depend on these lookup keys and partial predicates.
select pg_temp.assert_true(expected.index_name || ' partial index', i.indisvalid and
    pg_get_expr(i.indpred, i.indrelid) = expected.predicate and
    (select array_agg(pg_get_indexdef(i.indexrelid, key_no, true) order by key_no)
     from generate_series(1, i.indnkeyatts) key_no) = expected.keys and
    not exists (select from unnest(i.indoption) as flags(option_bits) where option_bits <> 0))
from (values
    ('idx_harness_exit_revocation_environment', 'harness_execution_exit'::regclass,
        '(((kind)::text = ''REMOTE''::text) AND ((status)::text = ANY ((ARRAY[''UNCONFIRMED''::character varying, ''ABANDONED''::character varying])::text[])) AND (access_revoked_at IS NULL))',
        array['environment_id']),
    ('idx_harness_execution_exit_unconfirmed_remote', 'harness_execution_exit'::regclass,
        '(((kind)::text = ANY ((ARRAY[''LOCAL_EXECUTION''::character varying, ''JOB''::character varying, ''REMOTE''::character varying])::text[])) AND ((status)::text = ''UNCONFIRMED''::text))',
        array['environment_id']),
    ('idx_harness_env_operation_exit_due', 'harness_env_operation_exit'::regclass,
        '(outcome IS NULL)',
        array['receipt_environment_id', 'receipt_daemon_instance_id', 'next_probe_at', 'execution_id']),
    ('idx_harness_env_operation_exit_copy_from', 'harness_env_operation_exit'::regclass,
        '(copy_from_environment_id IS NOT NULL)', array['copy_from_environment_id'])
) expected(index_name, table_id, predicate, keys)
left join pg_index i on i.indexrelid = to_regclass('public.' || expected.index_name)
    and i.indrelid = expected.table_id;

-- Cached ranges could let an admission observe a watermark above a future revocation.
select pg_temp.assert_true('authorization epochs are issued in order without cycling',
    (select seqcache = 1 and seqincrement = 1 and not seqcycle
     from pg_sequence where seqrelid = 'studio_authorization_epoch'::regclass));

insert into studio_user (id, username, password_hash, role) values
    (pg_temp.uid(1), 'probe-owner', 'not-a-real-hash', 'USER'),
    (pg_temp.uid(2), 'probe-other', 'not-a-real-hash', 'USER');
insert into provider (id, owner_user_id, name, kind, base_url) values
    (pg_temp.uid(10), pg_temp.uid(1), 'primary', 'openai', 'https://provider.invalid'),
    (pg_temp.uid(11), pg_temp.uid(2), 'primary', 'openai', 'https://provider.invalid');
select pg_temp.assert_true('provider generated normalized name key',
    (select name_key = 'primary' from provider where id = pg_temp.uid(10)));
select pg_temp.rejects('provider name is unique within owner',
    $$insert into provider(id,owner_user_id,name,kind)
      values(pg_temp.uid(12),pg_temp.uid(1),'PRIMARY','openai')$$,
    '23505');
select pg_temp.rejects('provider timeouts must be positive',
    $$update provider set model_call_timeout_millis=0 where id=pg_temp.uid(10)$$,
    '23514','ck_provider_timeouts');
select pg_temp.rejects('provider idle timeout must be positive',
    $$update provider set model_call_idle_timeout_millis=-1 where id=pg_temp.uid(10)$$,
    '23514','ck_provider_timeouts');
select pg_temp.rejects('provider retry status codes must not contain null',
    $$update provider set http_retry_status_codes=array[429,null] where id=pg_temp.uid(10)$$,
    '23514','ck_provider_http_retry_status_codes');
update provider set http_retry_status_codes=array[]::integer[] where id=pg_temp.uid(10);
select pg_temp.assert_true('provider empty retry status array stays distinct from null',
    (select http_retry_status_codes = array[]::integer[] from provider where id=pg_temp.uid(10)));
update provider set http_retry_status_codes=null where id=pg_temp.uid(10);
insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values
    (pg_temp.uid(20), pg_temp.uid(1), 'text', 'MODEL', pg_temp.uid(10), 'wire:model / opaque', '{}'),
    (pg_temp.uid(21), pg_temp.uid(2), 'text', 'MODEL', pg_temp.uid(11), 'other-wire', '{}');
insert into model (id, owner_user_id, name, kind, config) values
    (pg_temp.uid(22), pg_temp.uid(1), 'fallback', 'GROUP', '{}'),
    (pg_temp.uid(27), pg_temp.uid(1), 'another-group', 'GROUP', '{}');
select pg_temp.rejects('MODEL requires provider and model config',
    $$insert into model(id,owner_user_id,name,kind,upstream_model_id,config)
      values(pg_temp.uid(23),pg_temp.uid(1),'bad','MODEL','wire','{}')$$,
    '23514', 'ck_model_shape');
select pg_temp.rejects('GROUP disallows model fields and requires object config',
    $$insert into model(id,owner_user_id,name,kind,provider_id,config)
      values(pg_temp.uid(24),pg_temp.uid(1),'bad-group','GROUP',pg_temp.uid(10),'[]')$$,
    '23514');
select pg_temp.rejects('model provider must have same owner',
    $$insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)
      values(pg_temp.uid(25),pg_temp.uid(1),'foreign-provider','MODEL',pg_temp.uid(11),'wire','{}')$$,
    '23503');
select pg_temp.rejects('model names share owner namespace across kinds',
    $$insert into model(id,owner_user_id,name,kind,config)
      values(pg_temp.uid(26),pg_temp.uid(1),'TEXT','GROUP','{}')$$,
    '23505');

insert into model_group_member(group_model_id, position, owner_user_id, member_model_id, variant) values
    (pg_temp.uid(22), 0, pg_temp.uid(1), pg_temp.uid(20), 'default'),
    (pg_temp.uid(22), 1, pg_temp.uid(1), pg_temp.uid(20), 'reasoning');
insert into model_group_cooldown(group_model_id, member_model_id, variant, group_version, cooldown_until)
    values(pg_temp.uid(22), pg_temp.uid(20), 'default', 0, now() + interval '1 minute');
select pg_temp.rejects('group endpoint must have GROUP kind',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(pg_temp.uid(20),2,pg_temp.uid(1),pg_temp.uid(20),'default')$$,
    '23503');
select pg_temp.rejects('group member cannot reference another owner or wrong kind',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(pg_temp.uid(22),2,pg_temp.uid(1),pg_temp.uid(21),'default')$$,
    '23503');
select pg_temp.rejects('group member cannot reference GROUP kind as member',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(pg_temp.uid(22),2,pg_temp.uid(1),pg_temp.uid(27),'group-member')$$,
    '23503', 'fk_model_group_member_model');
select pg_temp.rejects('cooldown requires an existing group-member variant',
    $$insert into model_group_cooldown(group_model_id,member_model_id,variant,group_version,cooldown_until)
      values(pg_temp.uid(22),pg_temp.uid(20),'missing',0,now()+interval '1 minute')$$,
    '23503', 'fk_model_group_cooldown_member');
select pg_temp.rejects('group member variant is unique per model',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(pg_temp.uid(22),2,pg_temp.uid(1),pg_temp.uid(20),'default')$$,
    '23505');
select pg_temp.assert_true('same model accepts distinct group-member variants',
    (select count(distinct variant) = 2
       from model_group_member where group_model_id = pg_temp.uid(22)));
delete from model_group_member
    where group_model_id=pg_temp.uid(22) and member_model_id=pg_temp.uid(20) and variant='default';
select pg_temp.assert_true('deleting a group member cascades its cooldown',
    not exists (select 1 from model_group_cooldown
      where group_model_id=pg_temp.uid(22) and member_model_id=pg_temp.uid(20) and variant='default'));

insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
    values(pg_temp.uid(27),0,pg_temp.uid(1),pg_temp.uid(20),'default');
insert into model_group_cooldown(group_model_id,member_model_id,variant,group_version,cooldown_until)
    values(pg_temp.uid(27),pg_temp.uid(20),'default',0,now()+interval '1 minute');
delete from model where id=pg_temp.uid(27);
select pg_temp.assert_true('group deletion cascades members and cooldowns in one statement',
    not exists(select 1 from model_group_member where group_model_id=pg_temp.uid(27))
    and not exists(select 1 from model_group_cooldown where group_model_id=pg_temp.uid(27)));

insert into environment(id,owner_user_id,name,registration_token_hash,config) values
    (pg_temp.uid(40),pg_temp.uid(1),'dev',null,'{}'),
    (pg_temp.uid(41),pg_temp.uid(2),'other',null,'{}'),
    (pg_temp.uid(43),pg_temp.uid(1),'agent-local',null,'{}'),
    (pg_temp.uid(44),pg_temp.uid(2),'agent-foreign',null,'{}');

insert into agent(id, owner_user_id, name, driver, default_model_id, system_prompt, environment_id, runtime) values
    (pg_temp.uid(30), pg_temp.uid(1), 'builtin', 'builtin', pg_temp.uid(20), 'system', null, null),
    (pg_temp.uid(31), pg_temp.uid(1), 'local', 'local', null, null, pg_temp.uid(43), 'pi'),
    (pg_temp.uid(32), pg_temp.uid(2), 'foreign', 'local', null, null, pg_temp.uid(44), 'pi');
select pg_temp.rejects('Local requires an environment',
    $$insert into agent(id,owner_user_id,name,driver,runtime) values(pg_temp.uid(33),pg_temp.uid(1),'missing-env','local','pi')$$,
    '23514','ck_agent_environment_shape');
select pg_temp.rejects('Local environment must have the same owner',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values(pg_temp.uid(33),pg_temp.uid(1),'foreign-env','local',pg_temp.uid(44),'pi')$$,
    '23503','fk_agent_environment');
select pg_temp.rejects('bound environment cannot be physically deleted',
    $$delete from environment where id=pg_temp.uid(43)$$, '23503','fk_agent_environment');
insert into agent_subagent(agent_id, subagent_id, owner_user_id)
    values(pg_temp.uid(30), pg_temp.uid(31), pg_temp.uid(1));
select pg_temp.rejects('agent driver requires valid shape',
    $$insert into agent(id,owner_user_id,name,driver)
      values(pg_temp.uid(33),pg_temp.uid(1),'bad','builtin')$$,
    '23514');
select pg_temp.rejects('Builtin Agent cannot define local runtime fields',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id,runtime)
      values(pg_temp.uid(33),pg_temp.uid(1),'builtin-local-field','builtin',pg_temp.uid(20),'pi')$$,
    '23514','ck_agent_config_shape');
select pg_temp.rejects('Local Agent cannot define builtin fields',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime,variant)
      values(pg_temp.uid(33),pg_temp.uid(1),'local-builtin-field','local',pg_temp.uid(43),'pi','default')$$,
    '23514','ck_agent_config_shape');
select pg_temp.rejects('Local Agent requires a runtime',
    $$insert into agent(id,owner_user_id,name,driver,environment_id)
      values(pg_temp.uid(33),pg_temp.uid(1),'local-no-runtime','local',pg_temp.uid(43))$$,
    '23514','ck_agent_config_shape');
select pg_temp.rejects('Agent tools cannot contain null elements',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id,tools)
      values(pg_temp.uid(33),pg_temp.uid(1),'null-tool','builtin',pg_temp.uid(20),array['read',null])$$,
    '23514','ck_agent_tools_no_null');
select pg_temp.rejects('Agent launch arguments cannot contain null elements',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime,launch_args)
      values(pg_temp.uid(33),pg_temp.uid(1),'null-arg','local',pg_temp.uid(43),'claude',array[null])$$,
    '23514','ck_agent_launch_args_no_null');
select pg_temp.rejects('Agent runtime uses only reviewed runtime IDs',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime)
      values(pg_temp.uid(33),pg_temp.uid(1),'bad-runtime','local',pg_temp.uid(43),'unknown')$$,
    '23514','ck_agent_runtime');
insert into agent(id, owner_user_id, name, driver, default_model_id, variant, tools, deleted_at) values
    (pg_temp.uid(35), pg_temp.uid(1), 'deleted-builtin', 'builtin', null, 'default', array['read'], current_timestamp);
insert into agent(id, owner_user_id, name, driver, environment_id, runtime, launch_args, deleted_at) values
    (pg_temp.uid(36), pg_temp.uid(1), 'deleted-local', 'local', pg_temp.uid(43), 'claude', array['--verbose'], current_timestamp);
select pg_temp.rejects('agent default model must have same owner',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id)
      values(pg_temp.uid(34),pg_temp.uid(2),'foreign-model','builtin',pg_temp.uid(20))$$,
    '23503');
select pg_temp.rejects('subagent references stay within owner and cannot self-reference',
    $$insert into agent_subagent(agent_id,subagent_id,owner_user_id)
      values(pg_temp.uid(30),pg_temp.uid(32),pg_temp.uid(1))$$,
    '23503');
select pg_temp.rejects('agent cannot reference itself as subagent',
    $$insert into agent_subagent(agent_id,subagent_id,owner_user_id)
      values(pg_temp.uid(30),pg_temp.uid(30),pg_temp.uid(1))$$,
    '23514');

-- Skills belong to one owner; names are exact and only checked when the whole update is complete.
insert into storage_blob(id,sha256,size_bytes,media_type,ref_count)
    values(pg_temp.uid(700),repeat('7',64),1,'application/zip',1);
insert into skill_repository(id,owner_user_id,repository,branch,commit_id) values
    (pg_temp.uid(701),pg_temp.uid(1),'https://git.invalid/a','main',repeat('a',40)),
    (pg_temp.uid(702),pg_temp.uid(2),'https://git.invalid/a','main',repeat('a',40));
insert into skill(id,owner_user_id,repository_id,path,name,description,blob_id) values
    (pg_temp.uid(710),pg_temp.uid(1),pg_temp.uid(701),'a','review','a',pg_temp.uid(700)),
    (pg_temp.uid(711),pg_temp.uid(1),pg_temp.uid(701),'b','Review','b',pg_temp.uid(700)),
    (pg_temp.uid(712),pg_temp.uid(2),pg_temp.uid(702),'a','review','a',pg_temp.uid(700));
select pg_temp.rejects('a repository is added once per owner',
    $$insert into skill_repository(id,owner_user_id,repository,branch,commit_id)
      values(pg_temp.uid(703),pg_temp.uid(1),'https://git.invalid/a','dev',repeat('b',40))$$,
    '23505','uk_skill_repository_owner_repository');
select pg_temp.rejects('a skill repository must have the same owner',
    $$insert into skill(id,owner_user_id,repository_id,path,name,description,blob_id)
      values(pg_temp.uid(713),pg_temp.uid(1),pg_temp.uid(702),'c','c','c',pg_temp.uid(700))$$,
    '23503','fk_skill_repository');
select pg_temp.rejects('a skill name is unique within its owner',
    $$update skill set name='review' where id=pg_temp.uid(711)$$,
    '23505','uk_skill_owner_name');
update skill set name='Review' where id=pg_temp.uid(710);
update skill set name='review' where id=pg_temp.uid(711);
set constraints all immediate;
set constraints all deferred;
select pg_temp.rejects('a skill keeps its blob',
    $$delete from storage_blob where id=pg_temp.uid(700)$$,'23503','fk_skill_blob');
insert into agent(id,owner_user_id,name,driver,default_model_id)
    values(pg_temp.uid(714),pg_temp.uid(1),'skill-user','builtin',pg_temp.uid(20));
insert into agent_skill(agent_id,skill_id,owner_user_id,position)
    values(pg_temp.uid(714),pg_temp.uid(710),pg_temp.uid(1),0);
select pg_temp.rejects('an Agent cannot use a skill of another owner',
    $$insert into agent_skill(agent_id,skill_id,owner_user_id,position)
      values(pg_temp.uid(714),pg_temp.uid(712),pg_temp.uid(1),1)$$,
    '23503','fk_agent_skill_skill');
select pg_temp.rejects('Agent skill positions are distinct',
    $$insert into agent_skill(agent_id,skill_id,owner_user_id,position)
      values(pg_temp.uid(714),pg_temp.uid(711),pg_temp.uid(1),0)$$,
    '23505','uk_agent_skill_position');
select pg_temp.rejects('a referenced skill cannot be deleted',
    $$delete from skill where id=pg_temp.uid(710)$$,'23503','fk_agent_skill_skill');
delete from agent where id=pg_temp.uid(714);
select pg_temp.assert_true('deleting an Agent clears its skills',
    not exists(select from agent_skill where agent_id=pg_temp.uid(714)));

select pg_temp.rejects('environment daemon config must be object',
    $$insert into environment(id,owner_user_id,name,config)
      values(pg_temp.uid(42),pg_temp.uid(1),'array-config','[]')$$,
    '23514');

select pg_temp.assert_true('system defaults use the Cloudflare public STUN server',
    (select config #> '{mux,stunUrls}' = '["stun:stun.cloudflare.com:3478"]'::jsonb from system_setting where id=1));
select pg_temp.assert_true('system defaults keep the private destination allowlist empty',
    (select config #>> '{backendNetwork,allowedPrivateDestinations}' = '' from system_setting where id=1));
insert into system_identity(id,mux_static_key) values(1,decode(repeat('11',32),'hex'));
select pg_temp.rejects('Noise static key must have 32 bytes',
    $$update system_identity set mux_static_key=decode(repeat('00',31),'hex') where id=1$$,
    '23514','ck_system_identity_key_bytes');
select pg_temp.rejects('system_setting has no mux_static_key column',
    $$select mux_static_key from system_setting$$, '42703');
select pg_temp.assert_true('system_identity initialization time is independent of settings',
    exists(select 1 from system_identity where id=1 and created_at >= (select created_at from system_setting where id=1)));
insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,expires_at)
    values(pg_temp.uid(1),'probe.plugin',repeat('a',64),1,'CN',now()+interval '10 minutes');
select pg_temp.rejects('plugin auth attempt plugin id uses plugin format',
    $$insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,expires_at)
      values(pg_temp.uid(2),'Bad_Plugin',repeat('b',64),1,'CN',now()+interval '10 minutes')$$,
    '23514','ck_plugin_auth_attempt_plugin_id');
select pg_temp.rejects('plugin auth attempt expires after creation',
    $$insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,created_at,expires_at)
      values(pg_temp.uid(2),'probe.plugin.two',repeat('c',64),1,'CN',now(),now())$$,
    '23514','ck_plugin_auth_attempt_expiry_order');

-- A shared asset is valid only when its owner is the member recorded as sharer.
insert into chat_space(id,title,default_for_user_id) values(pg_temp.uid(50),'Probe space',pg_temp.uid(1));
insert into chat_space(id,title) values(pg_temp.uid(52),'Second space');
insert into chat_space_member(space_id,user_id,role) values
    (pg_temp.uid(50),pg_temp.uid(1),'OWNER'), (pg_temp.uid(50),pg_temp.uid(2),'MEMBER'),
    (pg_temp.uid(52),pg_temp.uid(2),'OWNER');
insert into chat_space_group(id,space_id,parent_group_id,name,position)
    values(pg_temp.uid(70),pg_temp.uid(52),null,'space-two-root',0);
select pg_temp.rejects('default space cannot be archived',
    $$update chat_space set archived_at=now() where id=pg_temp.uid(50)$$,
    '23514', 'ck_chat_space_default_active');
select pg_temp.rejects('user can have only one default space',
    $$insert into chat_space(id,title,default_for_user_id)
      values(pg_temp.uid(51),'Duplicate default',pg_temp.uid(1))$$,
    '23505', 'uk_chat_space_default_user');
insert into chat_space_environment(space_id,environment_id,shared_by_user_id)
    values(pg_temp.uid(50),pg_temp.uid(40),pg_temp.uid(1));
insert into chat_space_agent(space_id,agent_id,shared_by_user_id)
    values(pg_temp.uid(50),pg_temp.uid(30),pg_temp.uid(1));
select pg_temp.rejects('environment share must be by asset owner',
    $$insert into chat_space_environment(space_id,environment_id,shared_by_user_id)
      values(pg_temp.uid(50),pg_temp.uid(41),pg_temp.uid(1))$$,
    '23503', 'fk_chat_space_environment_owner_asset');
select pg_temp.rejects('agent share must be by asset owner',
    $$insert into chat_space_agent(space_id,agent_id,shared_by_user_id)
      values(pg_temp.uid(50),pg_temp.uid(32),pg_temp.uid(1))$$,
    '23503', 'fk_chat_space_agent_owner_asset');
select pg_temp.rejects('nonmember cannot share asset in another space',
    $$insert into chat_space_environment(space_id,environment_id,shared_by_user_id)
      values(pg_temp.uid(52),pg_temp.uid(40),pg_temp.uid(1))$$,
    '23503', 'fk_chat_space_environment_member');
insert into chat_space_environment(space_id,environment_id,shared_by_user_id)
    values(pg_temp.uid(50),pg_temp.uid(41),pg_temp.uid(2));
insert into chat_space_agent(space_id,agent_id,shared_by_user_id)
    values(pg_temp.uid(50),pg_temp.uid(32),pg_temp.uid(2));

insert into chat_space_group(id,space_id,parent_group_id,name,position) values
    (pg_temp.uid(60),pg_temp.uid(50),null,'root-a',0),
    (pg_temp.uid(61),pg_temp.uid(50),null,'root-b',1),
    (pg_temp.uid(62),pg_temp.uid(50),pg_temp.uid(60),'child',0);
select pg_temp.rejects('deferred group sibling position rejects duplicate',
    $$insert into chat_space_group(id,space_id,parent_group_id,name,position)
      values(pg_temp.uid(64),pg_temp.uid(50),null,'duplicate-position',0)$$,
    '23505', 'uk_chat_space_group_position');
select pg_temp.rejects('group parent must be in same space',
    $$insert into chat_space_group(id,space_id,parent_group_id,name,position)
      values(pg_temp.uid(63),pg_temp.uid(50),pg_temp.uid(70),'orphan',0)$$,
    '23503', 'fk_chat_space_group_parent');
set constraints all deferred;
update chat_space_group set position = 1 where id = pg_temp.uid(60);
update chat_space_group set position = 0 where id = pg_temp.uid(61);
set constraints all immediate;
select pg_temp.assert_true('group sibling positions swap and root parent is NULL',
    (select count(*) = 2 and count(*) filter(where parent_group_id is null) = 2
        and bool_and(position = case when id=pg_temp.uid(60) then 1 else 0 end)
     from chat_space_group where space_id=pg_temp.uid(50) and parent_group_id is null));

insert into harness_session(id,title,created_at) values
    (pg_temp.uid(70),'Session A',now()),(pg_temp.uid(75),'Borrowed environment',now()),
    (pg_temp.uid(72),'Session B',now()),(pg_temp.uid(73),'Root session',now()),
    (pg_temp.uid(74),'Spare session',now()),(pg_temp.uid(76),'Session in second space',now());
insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,created_by_user_id,
    environment_id,cwd) values
    ('EXISTING',pg_temp.uid(50),pg_temp.uid(60),0,pg_temp.uid(70),pg_temp.uid(1),pg_temp.uid(40),'/work/a'),
    ('EXISTING',pg_temp.uid(50),pg_temp.uid(60),1,pg_temp.uid(72),pg_temp.uid(1),pg_temp.uid(40),'/work/b'),
    ('EXISTING',pg_temp.uid(50),null,0,pg_temp.uid(73),pg_temp.uid(1),pg_temp.uid(40),'/work'),
    ('EXISTING',pg_temp.uid(50),null,1,pg_temp.uid(75),pg_temp.uid(2),pg_temp.uid(40),'/borrowed'),
    ('EXISTING',pg_temp.uid(52),pg_temp.uid(70),0,pg_temp.uid(76),pg_temp.uid(2),pg_temp.uid(41),'/other');
select pg_temp.rejects('deferred session position rejects duplicate',
    $$insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',pg_temp.uid(50),pg_temp.uid(60),0,pg_temp.uid(74),pg_temp.uid(1),pg_temp.uid(40),'/work')$$,
    '23505', 'uk_chat_space_session_position');
select pg_temp.rejects('placement requires a session',
    $$insert into chat_space_session(workspace_mode, space_id,group_id,position,created_by_user_id,environment_id,cwd)
      values('EXISTING',pg_temp.uid(50),null,2,pg_temp.uid(1),pg_temp.uid(40),'/work')$$,
    '23502');
select pg_temp.rejects('session requires environment',
    $$update chat_space_session set environment_id=null where session_id=pg_temp.uid(70)$$,
    '23502');
select pg_temp.rejects('existing session requires nonblank cwd',
    $$update chat_space_session set cwd=null where session_id=pg_temp.uid(70)$$,
    '23514', 'ck_chat_space_session_cwd');
select pg_temp.rejects('session requires workspace mode',
    $$insert into chat_space_session(space_id,position,session_id,created_by_user_id,environment_id,cwd)
      values(pg_temp.uid(52),9,pg_temp.uid(74),pg_temp.uid(1),pg_temp.uid(40),'/other')$$,
    '23502');
select pg_temp.rejects('session rejects blank cwd',
    $$update chat_space_session set cwd=' ' where session_id=pg_temp.uid(70)$$,
    '23514', 'ck_chat_space_session_cwd');
select pg_temp.rejects('session can only belong to one space',
    $$insert into chat_space_session(workspace_mode, space_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',pg_temp.uid(52),0,pg_temp.uid(70),pg_temp.uid(2),pg_temp.uid(41),'/other')$$,
    '23505', 'pk_chat_space_session');
select pg_temp.rejects('root session position rejects duplicate',
    $$insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',pg_temp.uid(50),null,0,pg_temp.uid(74),pg_temp.uid(1),pg_temp.uid(40),'/work')$$,
    '23505', 'uk_chat_space_session_position');
select pg_temp.rejects('session group must be in same space',
    $$insert into chat_space_session(workspace_mode, space_id,group_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',pg_temp.uid(50),pg_temp.uid(70),2,pg_temp.uid(74),pg_temp.uid(1),pg_temp.uid(40),'/work')$$,
    '23503', 'fk_chat_space_session_group');
set constraints all deferred;
update chat_space_session set position = 1 where session_id = pg_temp.uid(70);
update chat_space_session set position = 0 where session_id = pg_temp.uid(72);
update chat_space_session set position = 1 where session_id = pg_temp.uid(73);
update chat_space_session set position = 0 where session_id = pg_temp.uid(75);
set constraints all immediate;
select pg_temp.assert_true('group session positions swap together',
    (select count(*) = 2 and bool_and(position = case when session_id = pg_temp.uid(70) then 1 else 0 end)
     from chat_space_session where space_id=pg_temp.uid(50) and group_id=pg_temp.uid(60)));
select pg_temp.assert_true('root session positions swap',
    (select count(*) = 2 and bool_and(position = case when session_id = pg_temp.uid(75) then 0 else 1 end)
     from chat_space_session where space_id=pg_temp.uid(50) and group_id is null));
select pg_temp.assert_true('root session uses NULL group',
    (select count(*) = 1 and bool_and(group_id is null)
     from chat_space_session where space_id=pg_temp.uid(50) and session_id=pg_temp.uid(73)));
select pg_temp.assert_true('space member can borrow a shared owner environment',
    exists (select from chat_space_session i
      join chat_space_member m on (m.space_id,m.user_id) = (i.space_id,i.created_by_user_id)
      join chat_space_environment s on (s.space_id,s.environment_id) = (i.space_id,i.environment_id)
      where i.session_id=pg_temp.uid(75) and m.user_id=pg_temp.uid(2)
        and s.shared_by_user_id=pg_temp.uid(1)));
select pg_temp.rejects('referenced environment cannot be deleted',
    $$delete from environment where id=pg_temp.uid(40)$$,
    '23503', 'fk_chat_space_session_environment');

-- Both NEW_SESSION (explicit environment/cwd) and continuation (source session/thread)
-- are constrained at the relational layer; agent is mandatory in either case.
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at) values
    (pg_temp.uid(80),pg_temp.uid(70),null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(pg_temp.uid(81),pg_temp.uid(70),null,pg_temp.uid(80),repeat('a',64),'thread',
        pg_temp.uid(81),null,'USER',null,'RUNNABLE',1,0,now(),now());
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at)
    values(pg_temp.uid(86),pg_temp.uid(76),null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(pg_temp.uid(87),pg_temp.uid(76),null,pg_temp.uid(86),repeat('b',64),'other-space-thread',
        pg_temp.uid(87),null,'USER',null,'RUNNABLE',1,0,now(),now());
select pg_temp.rejects('thread max output tokens must be positive',
    $$update harness_thread set max_output_tokens=0 where id=pg_temp.uid(81)$$,
    '23514', 'ck_harness_thread_max_output_tokens');
select pg_temp.rejects('non-compaction thread rejects max output tokens',
    $$update harness_thread set max_output_tokens=128 where id=pg_temp.uid(81)$$,
    '23514', 'ck_harness_thread_max_output_tokens');

insert into harness_session(id,title,created_at) values(pg_temp.uid(901),'Managed session',now());
insert into chat_space_session(space_id,group_id,position,session_id,created_by_user_id,
    environment_id,cwd,workspace_mode)
    values(pg_temp.uid(50),pg_temp.uid(60),2,pg_temp.uid(901),pg_temp.uid(1),pg_temp.uid(40),null,'MANAGED');
select pg_temp.rejects('managed session rejects cwd',
    $$update chat_space_session set cwd='/managed' where session_id=pg_temp.uid(901)$$,
    '23514', 'ck_chat_space_session_cwd');
select pg_temp.rejects('existing session rejects managed null cwd combination',
    $$update chat_space_session set workspace_mode='MANAGED' where session_id=pg_temp.uid(70)$$,
    '23514', 'ck_chat_space_session_cwd');
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at) values
    (pg_temp.uid(902),pg_temp.uid(901),null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(pg_temp.uid(903),pg_temp.uid(901),null,pg_temp.uid(902),repeat('c',64),'managed-root',
        pg_temp.uid(903),null,'USER',null,'RUNNABLE',1,0,now(),now());
insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit)
    values(pg_temp.uid(901),pg_temp.uid(903),'/managed/thread',repeat('a',40));
select pg_temp.rejects('thread workspace requires real commit SHA',
    $$insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(pg_temp.uid(901),pg_temp.uid(903),'/managed/bad','not-a-sha')$$,
    '23514', 'ck_chat_space_thread_workspace_commit');
select pg_temp.rejects('thread workspace only belongs to MANAGED session',
    $$insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(pg_temp.uid(70),pg_temp.uid(81),'/work/a',repeat('b',40))$$,
    '23514', 'ck_chat_space_thread_workspace_managed');
select pg_temp.rejects('thread workspace rejects cross-session thread',
    $$insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(pg_temp.uid(901),pg_temp.uid(81),'/managed/other',repeat('c',40))$$,
    '23503', 'fk_chat_space_thread_workspace_thread');
delete from harness_thread where id=pg_temp.uid(903);
select pg_temp.assert_true('thread workspace follows thread deletion',
    not exists(select 1 from chat_space_thread_workspace where session_id=pg_temp.uid(901)));
insert into chat_space_schedule_creation(schedule_id,actor_user_id,space_id,request_key,request_hash)
    values(pg_temp.uid(90),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(91),repeat('d',64)),
          (pg_temp.uid(94),pg_temp.uid(2),pg_temp.uid(50),pg_temp.uid(91),repeat('2',64)),
          (pg_temp.uid(95),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(92),repeat('3',64));
select pg_temp.rejects('schedule creation keys are unique per actor and space',
    $$insert into chat_space_schedule_creation(schedule_id,actor_user_id,space_id,request_key,request_hash)
      values(pg_temp.uid(96),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(91),repeat('4',64))$$,
    '23505', 'uk_chat_space_schedule_creation_request');
insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,owner_user_id,
    target_kind,group_id,agent_id,environment_id,workspace_mode,cwd)
    values(pg_temp.uid(50),pg_temp.uid(90),'new session','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(60),pg_temp.uid(30),pg_temp.uid(40),'EXISTING','/work');
insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,owner_user_id,
    target_kind,agent_id,session_id,thread_id)
    values(pg_temp.uid(50),pg_temp.uid(94),'continue session','continue',true,'{}','UTC',
        pg_temp.uid(2),'CONTINUE',pg_temp.uid(30),pg_temp.uid(70),pg_temp.uid(81));
insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
    owner_user_id,target_kind,agent_id,session_id,thread_id)
    values(pg_temp.uid(50),pg_temp.uid(95),'branch session','branch',true,'{}','UTC',
        pg_temp.uid(1),'BRANCH',pg_temp.uid(30),pg_temp.uid(70),pg_temp.uid(81));
update chat_space_schedule set group_id = null where id = pg_temp.uid(90);
select pg_temp.rejects('NEW_SESSION excludes source session and thread',
    $$update chat_space_schedule set session_id=pg_temp.uid(70), thread_id=pg_temp.uid(81)
      where id=pg_temp.uid(90)$$, '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('CONTINUE requires a source thread',
    $$update chat_space_schedule set thread_id=null where id=pg_temp.uid(94)$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('CONTINUE cannot override session binding',
    $$update chat_space_schedule set environment_id=pg_temp.uid(40), cwd='/work/a'
      where id=pg_temp.uid(94)$$, '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('BRANCH requires a source session',
    $$update chat_space_schedule set session_id=null where id=pg_temp.uid(95)$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('schedule trigger must be an object',
    $$update chat_space_schedule set trigger='[]'::jsonb where id=pg_temp.uid(90)$$,
    '23514', 'ck_chat_space_schedule_trigger_object');
select pg_temp.rejects('schedule time zone must not be blank',
    $$update chat_space_schedule set time_zone='   ' where id=pg_temp.uid(90)$$,
    '23514', 'ck_chat_space_schedule_time_zone_nonblank');
select pg_temp.rejects('schedule requires an agent',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,environment_id,cwd)
      values(pg_temp.uid(50),pg_temp.uid(91),'bad','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(40),'/work')$$,
    '23502');
select pg_temp.rejects('NEW_SESSION target requires environment and cwd',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,agent_id)
      values(pg_temp.uid(50),pg_temp.uid(92),'bad','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(30))$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('NEW_SESSION requires explicit workspace mode',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,agent_id,environment_id,cwd)
      values(pg_temp.uid(50),pg_temp.uid(92),'bad','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(30),pg_temp.uid(40),'/work')$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('MANAGED NEW_SESSION rejects a user directory',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,agent_id,environment_id,workspace_mode,cwd)
      values(pg_temp.uid(50),pg_temp.uid(92),'bad','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(30),pg_temp.uid(40),'MANAGED','/work')$$,
    '23514', 'ck_chat_space_schedule_target');
insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
    owner_user_id,target_kind,agent_id,environment_id,workspace_mode,cwd)
    values(pg_temp.uid(50),pg_temp.uid(92),'managed new session','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(30),pg_temp.uid(40),'MANAGED',null);
select pg_temp.rejects('CONTINUE rejects an explicit workspace mode',
    $$update chat_space_schedule set workspace_mode='EXISTING' where id=pg_temp.uid(94)$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('BRANCH rejects a workspace mode and directory',
    $$update chat_space_schedule set workspace_mode='MANAGED', cwd=null
      where id=pg_temp.uid(95)$$, '23514', 'ck_chat_space_schedule_target');
delete from chat_space_schedule where id=pg_temp.uid(92);
select pg_temp.rejects('schedule group must be in same space',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,group_id,agent_id,environment_id,workspace_mode,cwd)
      values(pg_temp.uid(50),pg_temp.uid(93),'bad','hello',true,'{}','UTC',
        pg_temp.uid(1),'NEW_SESSION',pg_temp.uid(70),pg_temp.uid(30),pg_temp.uid(40),'EXISTING','/work')$$,
    '23503', 'fk_chat_space_schedule_group');
select pg_temp.rejects('BRANCH excludes environment, cwd, mode, and group',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,group_id,agent_id,environment_id,workspace_mode,cwd,
      session_id,thread_id)
      values(pg_temp.uid(50),pg_temp.uid(96),'bad branch','branch',true,'{}','UTC',
        pg_temp.uid(1),'BRANCH',pg_temp.uid(60),pg_temp.uid(30),pg_temp.uid(40),
        'MANAGED','/work',pg_temp.uid(70),pg_temp.uid(81))$$,
    '23514', 'ck_chat_space_schedule_target');
select pg_temp.rejects('schedule session must be placed in the same space',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,agent_id,session_id,thread_id)
      values(pg_temp.uid(50),pg_temp.uid(97),'wrong space','continue',true,'{}','UTC',
        pg_temp.uid(1),'CONTINUE',pg_temp.uid(30),pg_temp.uid(76),pg_temp.uid(87))$$,
    '23503', 'fk_chat_space_schedule_session_placement');
select pg_temp.rejects('Entry turn path count must be nonnegative',
    $$update harness_entry set path_turn_count = -1 where id = pg_temp.uid(80)$$,
    '23514', 'ck_harness_entry_path_counts_nonnegative');
select pg_temp.rejects('Entry tool path count must be nonnegative',
    $$update harness_entry set path_tool_call_count = -1 where id = pg_temp.uid(80)$$,
    '23514', 'ck_harness_entry_path_counts_nonnegative');
select pg_temp.rejects('schedule thread must belong to its target session',
    $$insert into chat_space_schedule(space_id,id,title,message,enabled,trigger,time_zone,
      owner_user_id,target_kind,agent_id,session_id,thread_id)
      values(pg_temp.uid(50),pg_temp.uid(98),'wrong session','continue',true,'{}','UTC',
        pg_temp.uid(1),'CONTINUE',pg_temp.uid(30),pg_temp.uid(70),pg_temp.uid(87))$$,
    '23503', 'fk_chat_space_schedule_thread');

update chat_space_schedule set enabled=false where id=pg_temp.uid(94);
delete from chat_space_member where space_id=pg_temp.uid(50) and user_id=pg_temp.uid(2);
select pg_temp.assert_true('removing sharer cascades only their shares',
    (select array_agg(environment_id) = array[pg_temp.uid(40)]
     from chat_space_environment where space_id=pg_temp.uid(50)) and
    (select array_agg(agent_id) = array[pg_temp.uid(30)]
     from chat_space_agent where space_id=pg_temp.uid(50)));
select pg_temp.assert_true('paused schedule retains creator after membership removal',
    (select owner_user_id=pg_temp.uid(2) and not enabled from chat_space_schedule where id=pg_temp.uid(94)));

-- BLOB uploads and independently expiring host receipts.
insert into storage_upload(id,candidate_blob_id,filename,declared_media_type,declared_size_bytes,declared_sha256)
values(pg_temp.uid(99),pg_temp.uid(98),'blob.bin','application/octet-stream',1,repeat('9',64));
insert into temp_upload(id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(pg_temp.uid(100),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(70),pg_temp.uid(81),pg_temp.uid(40),'/work/a','image.png','image/png',4,repeat('a',64),now()+interval '1 hour');
update temp_upload set consumed_at=now(), consumed_session_id=target_session_id, updated_at=current_timestamp where id=pg_temp.uid(100);
select pg_temp.rejects('TEMP is expired at expires_at',
    $$update temp_upload set consumed_at=expires_at where id=pg_temp.uid(100)$$,
    '23514','ck_temp_upload_binding');
select pg_temp.rejects('TEMP target thread must belong to target session',
    $$insert into temp_upload(id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
      values(pg_temp.uid(102),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(70),pg_temp.uid(87),pg_temp.uid(40),'/work/a','x','text/plain',0,repeat('a',64),now()+interval '1 hour')$$,
    '23503','fk_temp_upload_target_thread');
select pg_temp.rejects('TEMP target session and thread must be supplied together',
    $$insert into temp_upload(id,owner_user_id,space_id,target_session_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
      values(pg_temp.uid(103),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(70),pg_temp.uid(40),'/work/a','x','text/plain',0,repeat('a',64),now()+interval '1 hour')$$,
    '23514','ck_temp_upload_binding');
insert into temp_upload(id,owner_user_id,space_id,creation_key_hash,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
    values(pg_temp.uid(104),pg_temp.uid(1),pg_temp.uid(50),repeat('b',64),pg_temp.uid(40),'/new','file','text/plain',4,repeat('a',64),now()+interval '1 hour');
select pg_temp.rejects('TEMP consumption timestamp requires consumed session ownership',
    $$update temp_upload set consumed_at=now() where id=pg_temp.uid(104)$$,
    '23514','ck_temp_upload_binding');

-- Target removal and consumed Session deletion cascade receipts independently of placement.
insert into harness_session(id,title,created_at) values(pg_temp.uid(109),'Temp receipt session',now());
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count,created_at)
values(pg_temp.uid(112),pg_temp.uid(109),null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
values(pg_temp.uid(113),pg_temp.uid(109),null,pg_temp.uid(112),repeat('c',64),'temp-target',
    pg_temp.uid(113),null,'USER',null,'RUNNABLE',1,0,now(),now());
insert into temp_upload(id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(pg_temp.uid(110),pg_temp.uid(1),pg_temp.uid(50),pg_temp.uid(109),pg_temp.uid(113),pg_temp.uid(40),'/work','x','text/plain',0,repeat('d',64),now()+interval '1 hour');
insert into temp_upload(id,owner_user_id,space_id,creation_key_hash,consumed_session_id,consumed_at,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(pg_temp.uid(114),pg_temp.uid(1),pg_temp.uid(50),repeat('e',64),pg_temp.uid(109),now(),pg_temp.uid(40),'/new','y','text/plain',0,repeat('d',64),now()+interval '1 hour');
delete from harness_thread where id=pg_temp.uid(113);
delete from harness_entry where id=pg_temp.uid(112);
delete from harness_session where id=pg_temp.uid(109);
select pg_temp.assert_true('target removal and consumed session deletion cascade receipts',
    not exists(select from temp_upload where id in (pg_temp.uid(110),pg_temp.uid(114))));

-- Temp archives are owned by the exact Session/Blob reference, not the Temp receipt.
insert into storage_blob(id,sha256,size_bytes,media_type,ref_count) values
    (pg_temp.uid(106),repeat('a',64),4,'image/png',2),
    (pg_temp.uid(107),repeat('b',64),4,'image/png',1);
insert into session_blob_ref(session_id,blob_id) values
    (pg_temp.uid(70),pg_temp.uid(106)),(pg_temp.uid(70),pg_temp.uid(107));
insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
    values(pg_temp.uid(70),pg_temp.uid(100),pg_temp.uid(106));
select pg_temp.rejects('a session may archive each receipt only once, even to another blob',
    $$insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
      values(pg_temp.uid(70),pg_temp.uid(100),pg_temp.uid(107))$$,
    '23505', 'pk_temp_upload_archive');
select pg_temp.rejects('an archive requires a blob reference in its own session',
    $$insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
      values(pg_temp.uid(75),pg_temp.uid(100),pg_temp.uid(106))$$,
    '23503', 'fk_temp_upload_archive_ref');
select pg_temp.rejects('a blob is restricted while its session reference exists',
    $$delete from storage_blob where id=pg_temp.uid(106)$$,
    '23503', 'fk_session_blob_ref_blob');
-- A standalone Session isolates this FK from other Session dependents.
insert into harness_session(id,title,created_at) values(pg_temp.uid(108),'Archive session',now());
insert into session_blob_ref(session_id,blob_id) values(pg_temp.uid(108),pg_temp.uid(106));
select pg_temp.rejects('a session is restricted while its blob reference exists',
    $$delete from harness_session where id=pg_temp.uid(108)$$,
    '23503', 'fk_session_blob_ref_session');
insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
    values(pg_temp.uid(108),pg_temp.uid(100),pg_temp.uid(106));
delete from session_blob_ref where session_id=pg_temp.uid(70) and blob_id=pg_temp.uid(106);
select pg_temp.assert_true('deleting a session blob reference cascades only its own archive',
    not exists (select from temp_upload_archive where session_id=pg_temp.uid(70)
        and temp_upload_id=pg_temp.uid(100)) and
    exists (select from temp_upload_archive where session_id=pg_temp.uid(108)
        and temp_upload_id=pg_temp.uid(100)));

-- A completed local execution carries a frozen plan; terminal success requires a terminal entry.
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at)
    values(pg_temp.uid(82),pg_temp.uid(70),pg_temp.uid(80),'TURN_START','{"reason":"INPUT"}',1,0,now()),
          (pg_temp.uid(83),pg_temp.uid(70),pg_temp.uid(82),'TURN_END','{}',1,0,now()),
          (pg_temp.uid(88),pg_temp.uid(76),pg_temp.uid(86),'TURN_START','{"reason":"INPUT"}',1,0,now()),
          (pg_temp.uid(89),pg_temp.uid(76),pg_temp.uid(88),'TURN_END','{}',1,0,now()),
          (pg_temp.uid(92),pg_temp.uid(70),pg_temp.uid(83),'TURN_START','{"reason":"INPUT"}',2,0,now()),
          (pg_temp.uid(93),pg_temp.uid(70),pg_temp.uid(92),'TURN_END','{}',2,0,now()),
          (pg_temp.uid(94),pg_temp.uid(70),pg_temp.uid(93),'TURN_START','{"reason":"INPUT"}',3,0,now());
insert into local_execution(id,session_id,thread_id,launch_entry_id,terminal_entry_id,
    environment_id,plan,terminal_status)
    values(pg_temp.uid(84),pg_temp.uid(70),pg_temp.uid(81),pg_temp.uid(82),pg_temp.uid(83),
        pg_temp.uid(40),'{}','SUCCEEDED');
select pg_temp.rejects('local launch entry must belong to its session',
    $$insert into local_execution(id,session_id,thread_id,launch_entry_id,
      environment_id,plan)
      values(pg_temp.uid(90),pg_temp.uid(70),pg_temp.uid(81),pg_temp.uid(88),pg_temp.uid(40),'{}')$$,
    '23503', 'fk_local_execution_launch');
insert into local_execution(id,session_id,thread_id,launch_entry_id,environment_id,plan)
    values(pg_temp.uid(91),pg_temp.uid(70),pg_temp.uid(81),pg_temp.uid(92),pg_temp.uid(40),'{}');
select pg_temp.rejects('local terminal entry must belong to its session',
    $$update local_execution set terminal_entry_id=pg_temp.uid(89),terminal_status='SUCCEEDED'
      where id=pg_temp.uid(91)$$,
    '23503', 'fk_local_execution_terminal');

select pg_temp.rejects('local last turn end entry must belong to its session',
    $$update local_execution set last_turn_end_entry_id=pg_temp.uid(89)
      where id=pg_temp.uid(91)$$,
    '23503', 'fk_local_execution_last_turn_end');

select pg_temp.rejects('terminal local execution requires terminal entry',
    $$insert into local_execution(id,session_id,thread_id,launch_entry_id,
      environment_id,plan,terminal_status)
      values(pg_temp.uid(85),pg_temp.uid(70),pg_temp.uid(81),pg_temp.uid(94),
        pg_temp.uid(40),'{}','SUCCEEDED')$$,
    '23514', 'ck_local_execution_terminal');
select pg_temp.rejects('terminal entry must differ from launch entry',
    $$update local_execution set terminal_entry_id=launch_entry_id,terminal_status='CANCELLED'
      where id=pg_temp.uid(91)$$,
    '23514', 'ck_local_execution_terminal');
select pg_temp.rejects('local turn terminal status rejects UNKNOWN',
    $$update local_execution set terminal_status='UNKNOWN' where id=pg_temp.uid(84)$$,
    '23514', 'ck_local_execution_terminal');

-- The mutable journal must retain its object shape.
select pg_temp.rejects('local journal must be an object',
    $$update local_execution set journal='[]'::jsonb where id=pg_temp.uid(91)$$,
    '23514', 'local_execution_journal_check');

-- A logical turn and each concrete exit are independently recorded.
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,status,created_at)
    values(pg_temp.uid(110),pg_temp.uid(81),pg_temp.uid(82),pg_temp.uid(84),1,pg_temp.uid(109),
        'LOCAL_EXECUTION',null,pg_temp.uid(40),'UNCONFIRMED',now()),
          (pg_temp.uid(112),pg_temp.uid(81),pg_temp.uid(82),pg_temp.uid(84),1,pg_temp.uid(109),
        'REMOTE',pg_temp.uid(110),pg_temp.uid(41),'UNCONFIRMED',now());
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,capability,status,created_at)
    values(pg_temp.uid(113),pg_temp.uid(81),pg_temp.uid(82),pg_temp.uid(113),1,pg_temp.uid(109),
        'JOB',null,pg_temp.uid(40),'process.exec','UNCONFIRMED',now());
select pg_temp.rejects('job must not have a parent',
    $$update harness_execution_exit set parent_execution_id=pg_temp.uid(110)
      where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_execution_exit_scope');
select pg_temp.rejects('job must have an environment',
    $$update harness_execution_exit set environment_id=null where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_execution_exit_scope');
select pg_temp.rejects('job cannot claim a Studio exit',
    $$update harness_execution_exit set status='OWNER_EXITED',confirmed_at=now()
      where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_execution_exit_evidence');
update harness_execution_exit set access_revoked_at=now(),
    status='ABANDONED',abandoned_at=now() where execution_id=pg_temp.uid(113);
update harness_execution_exit set status='REMOTE_ACKNOWLEDGED',confirmed_at=now()
    where execution_id=pg_temp.uid(113);
select pg_temp.assert_true('job confirmation preserves abandonment and revocation',
    (select abandoned_at is not null and access_revoked_at is not null
        from harness_execution_exit where execution_id=pg_temp.uid(113)));
delete from harness_execution_exit where execution_id=pg_temp.uid(113);
select pg_temp.rejects('execution turn association must reference an entry',
    $$update harness_execution_exit set turn_start_entry_id=pg_temp.uid(999)
      where execution_id=pg_temp.uid(110)$$,
    '23503', 'fk_harness_execution_exit_turn_start');
select pg_temp.rejects('an operation must retain its parent execution',
    $$update harness_execution_exit set parent_execution_id=null where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_execution_exit_scope');
select pg_temp.rejects('logical terminal does not establish exit evidence',
    $$update harness_execution_exit set status='REMOTE_ACKNOWLEDGED' where execution_id=pg_temp.uid(110)$$,
    '23514', 'ck_harness_execution_exit_evidence');
update harness_execution_exit set access_revoked_at=now()
    where execution_id=pg_temp.uid(110);
select pg_temp.assert_true('access revocation leaves exit unconfirmed',
    (select status='UNCONFIRMED' and confirmed_at is null from harness_execution_exit
      where execution_id=pg_temp.uid(110)));
update harness_execution_exit set status='ABANDONED', abandoned_at=now() where execution_id=pg_temp.uid(110);
update harness_execution_exit set status='REMOTE_ACKNOWLEDGED', confirmed_at=now() where execution_id=pg_temp.uid(110);
select pg_temp.assert_true('a confirmed exit preserves abandonment and does not settle children',
    (select status='REMOTE_ACKNOWLEDGED' and abandoned_at is not null from harness_execution_exit
      where execution_id=pg_temp.uid(110)) and
    (select count(*)=1 from harness_execution_exit where parent_execution_id=pg_temp.uid(110)
      and status='UNCONFIRMED'));

-- Both operation shapes extend a REMOTE exit fact. A COPY may publish on the initiating host.
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,status,created_at)
    values(pg_temp.uid(113),pg_temp.uid(81),pg_temp.uid(82),pg_temp.uid(84),1,pg_temp.uid(109),
        'REMOTE',pg_temp.uid(110),pg_temp.uid(40),'UNCONFIRMED',now());
insert into harness_env_operation_exit(execution_id,kind,source_execution_id,
    control_id,copy_from_environment_id,receipt_environment_id,receipt_daemon_instance_id,probe_until,next_probe_at)
    values(pg_temp.uid(112),'EXEC',pg_temp.uid(110),pg_temp.uid(82),
        null,pg_temp.uid(41),pg_temp.uid(114),now()+interval '1 hour',now()),
          (pg_temp.uid(113),'COPY',pg_temp.uid(110),pg_temp.uid(82),
        pg_temp.uid(41),pg_temp.uid(40),pg_temp.uid(115),now()+interval '1 hour',now());
select pg_temp.rejects('operation kind must be EXEC or COPY',
    $$update harness_env_operation_exit set kind='OTHER' where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_kind');
select pg_temp.rejects('EXEC forbids a copy source',
    $$update harness_env_operation_exit set copy_from_environment_id=receipt_environment_id
      where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_kind');
select pg_temp.rejects('COPY requires a copy source',
    $$update harness_env_operation_exit set copy_from_environment_id=null
      where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_env_operation_exit_kind');
select pg_temp.rejects('COPY source and receipt environments must differ',
    $$update harness_env_operation_exit set copy_from_environment_id=receipt_environment_id
      where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_env_operation_exit_kind');
select pg_temp.rejects('EXEC rejects COPY outcomes',
    $$update harness_env_operation_exit set outcome='COMPLETE' where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_outcome');
select pg_temp.rejects('COPY rejects EXEC outcomes',
    $$update harness_env_operation_exit set outcome='EXITED' where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_env_operation_exit_outcome');
select pg_temp.rejects('pending EXEC forbids an exit code',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='NOT_STARTED'
    where execution_id in (pg_temp.uid(112),pg_temp.uid(113));
select pg_temp.rejects('NOT_STARTED EXEC forbids an exit code',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='COMPLETE' where execution_id=pg_temp.uid(113);
select pg_temp.rejects('COPY forbids an exit code even with a terminal outcome',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=pg_temp.uid(113)$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='EXITED', exit_code=0 where execution_id=pg_temp.uid(112);
update harness_env_operation_exit set outcome='TERMINATED', exit_code=4294967295
    where execution_id=pg_temp.uid(112);
select pg_temp.rejects('exit code cannot be negative',
    $$update harness_env_operation_exit set exit_code=-1 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_code');
select pg_temp.rejects('exit code cannot exceed uint32',
    $$update harness_env_operation_exit set exit_code=4294967296 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set probe_attempt=4 where execution_id=pg_temp.uid(112);
select pg_temp.rejects('probe attempt cannot be negative',
    $$update harness_env_operation_exit set probe_attempt=-1 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_probe');
select pg_temp.rejects('probe attempt cannot exceed four',
    $$update harness_env_operation_exit set probe_attempt=5 where execution_id=pg_temp.uid(112)$$,
    '23514', 'ck_harness_env_operation_exit_probe');
delete from harness_execution_exit where execution_id=pg_temp.uid(112);
select pg_temp.assert_true('deleting the exit fact cascades its operation exit',
    not exists (select from harness_env_operation_exit where execution_id=pg_temp.uid(112)) and
    exists (select from harness_env_operation_exit where execution_id=pg_temp.uid(113)));

select pg_temp.rejects('plugin auth attempt requires nonce or claim hash',
    $$update plugin_auth_attempt set nonce_hash=null, claim_hash=null
      where owner_user_id=pg_temp.uid(1) and plugin_id='probe.plugin'$$,
    '23514', 'ck_plugin_auth_attempt_hash_exclusive');
select pg_temp.rejects('plugin auth attempt cannot hold both hashes',
    $$update plugin_auth_attempt set claim_hash=repeat('d',64)
      where owner_user_id=pg_temp.uid(1) and plugin_id='probe.plugin'$$,
    '23514', 'ck_plugin_auth_attempt_hash_exclusive');
update plugin_auth_attempt set nonce_hash=null, claim_hash=repeat('d',64)
    where owner_user_id=pg_temp.uid(1) and plugin_id='probe.plugin';
select pg_temp.assert_true('claimed attempt clears challenge hash',
    exists(select 1 from plugin_auth_attempt where owner_user_id=pg_temp.uid(1) and plugin_id='probe.plugin'
      and nonce_hash is null and claim_hash is not null));

insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,status)
    values(pg_temp.uid(1),'opencli','{}','STATIC_KEY','CONNECTED');
select pg_temp.rejects('static key credential cannot carry route region or refresh times',
    $$update plugin_credential set region='CN' where owner_user_id=pg_temp.uid(1) and plugin_id='opencli'$$,
    '23514', 'ck_plugin_credential_auth_shape');
select pg_temp.rejects('deep link credential requires region and refresh times',
    $$insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,region,status)
      values(pg_temp.uid(1),'probe.deep','{}','DEEP_LINK','CN','CONNECTED')$$,
    '23514', 'ck_plugin_credential_auth_shape');
insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,region,expires_at,next_refresh_at,status)
    values(pg_temp.uid(1),'probe.deep','{}','DEEP_LINK','CN',now()+interval '1 hour',now()+interval '10 minutes','CONNECTED');
select pg_temp.rejects('deep link credential rejects null region despite non-null expiry',
    $$update plugin_credential set region=null where owner_user_id=pg_temp.uid(1) and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
select pg_temp.rejects('deep link credential rejects empty region',
    $$update plugin_credential set region='' where owner_user_id=pg_temp.uid(1) and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
select pg_temp.rejects('deep link credential rejects whitespace-only region',
    $$update plugin_credential set region='   ' where owner_user_id=pg_temp.uid(1) and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
select pg_temp.rejects('deep link credential rejects padded region',
    $$update plugin_credential set region=' CN ' where owner_user_id=pg_temp.uid(1) and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
select pg_temp.rejects('plugin credential auth kind is closed to existing policies',
    $$update plugin_credential set auth_kind='OAUTH2' where owner_user_id=pg_temp.uid(1) and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_kind');
select pg_temp.rejects('join requires a parent thread',
    $$insert into harness_thread_join(invocation_id,child_thread_id,source_command_sequence,title,delivery)
      values(pg_temp.uid(900),pg_temp.uid(901),1,'Child','NOTIFY_PARENT')$$,
    '23502');
select pg_temp.assert_true('media processing timeout defaults to 30 seconds',
    (select config #> '{storageMedia,mediaProcessTimeoutMillis}' = '30000'::jsonb
     from system_setting where id = 1));

rollback;
\echo PASS target V1 database contract probes
