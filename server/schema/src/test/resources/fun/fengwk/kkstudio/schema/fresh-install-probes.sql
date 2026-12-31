-- PostgreSQL 17 contract probes for the fresh-install V1 target.
-- Run only in the isolated database owned by FreshInstallSchemaContractTest.
-- End each statement with a semicolon at the end of a line. :uuid(n) is a fixture UUID.
-- Return (label, boolean) for assertions or (label, SQL, SQLSTATE [, constraint]) for rejections.

values ('no application routines or user-defined triggers',
    not exists (select from pg_proc where pronamespace = 'public'::regnamespace)
    and not exists (select from pg_trigger t join pg_class c on c.oid = t.tgrelid
                    where c.relnamespace = 'public'::regnamespace and not t.tgisinternal));

-- The target inventory is exact; omit Flyway's history table from public.
values ('exact V1 public table inventory',
    (select array_agg(tablename::text order by tablename::text collate "C") = array[
        'agent', 'agent_share', 'agent_subagent', 'builtin_model_invocation',
        'cluster_node', 'durable_work', 'environment', 'environment_connection',
        'environment_mcp_server', 'environment_share', 'environment_skill_package', 'harness_control_authorization',
        'harness_entry', 'harness_env_operation_exit', 'harness_execution_exit', 'harness_job_wait',
        'harness_session', 'harness_shell_job', 'harness_thread', 'harness_thread_command',
        'harness_thread_join', 'harness_thread_stop_receipt', 'harness_tool_invocation', 'local_execution',
        'local_subagent', 'local_subagent_item', 'local_thread_binding', 'mcp_server',
        'model', 'model_group_cooldown', 'model_group_member', 'plugin_auth_attempt',
        'plugin_configuration', 'plugin_credential', 'provider', 'realtime_subscription',
        'schedule', 'schedule_creation', 'schedule_run', 'session_blob_ref',
        'skill_package', 'snowflake_id_worker', 'space', 'space_command_dispatch',
        'space_creation', 'space_folder', 'space_member', 'space_rebuild_confirmation',
        'space_session', 'space_thread_operation', 'space_thread_workspace', 'space_workspace_cleanup',
        'storage_blob', 'storage_file_grant', 'storage_image_model_view', 'storage_object_cleanup',
        'storage_upload', 'system_identity', 'system_setting', 'temp_upload',
        'temp_upload_archive', 'user_account', 'user_cli_confirmation', 'user_login_session', 'workbench_tab',
        'workspace_checkpoint'
    ]::text[] from pg_tables where schemaname = 'public'
        and tablename::text <> 'flyway_schema_history'));

select 'public table comments' || coalesce(': missing ' ||
    string_agg(c.relname, ', ' order by c.relname), ''), count(*) = 0
from pg_class c join pg_namespace n on n.oid = c.relnamespace
where n.nspname = 'public' and c.relkind in ('r', 'p')
  and c.relname <> 'flyway_schema_history'
  and nullif(btrim(obj_description(c.oid, 'pg_class')), '') is null;

values ('Entry path counters are non-null integers',
    (select count(*) = 2 and bool_and(data_type = 'integer' and is_nullable = 'NO')
     from information_schema.columns
     where table_schema = 'public' and table_name = 'harness_entry'
       and column_name in ('path_turn_count', 'path_tool_call_count')));

values ('worker table starts with all 256 unclaimed slots',
    (select count(*) = 256 and min(worker_id) = 0 and max(worker_id) = 255
         and bool_and(owner_token is null and until_ms = 0) from snowflake_id_worker));
values ('worker slot lower bound', $$insert into snowflake_id_worker(worker_id) values(-1)$$, '23514');
values ('worker slot upper bound', $$insert into snowflake_id_worker(worker_id) values(256)$$, '23514');
values ('worker window cannot be negative', $$update snowflake_id_worker set until_ms=-1 where worker_id=0$$, '23514');
values ('worker slot is unique', $$insert into snowflake_id_worker(worker_id) values(0)$$, '23505');

values ('only non-business references and the worker token retain UUID types',
    (select array_agg(table_name || '.' || column_name order by table_name collate "C", column_name collate "C") = array[
        'cluster_node.id', 'durable_work.lease_token', 'environment_connection.cluster_node_id', 'environment_connection.daemon_instance_id',
        'environment_connection.lease_token', 'environment_connection.route_generation', 'harness_env_operation_exit.receipt_daemon_instance_id', 'harness_env_operation_exit.request_key',
        'harness_execution_exit.owner_lease_token', 'harness_thread_command.idempotency_key', 'harness_thread_command.stop_request_id', 'harness_thread_stop_receipt.root_stop_request_id',
        'harness_thread_stop_receipt.stop_request_id', 'local_execution.daemon_instance_id', 'local_execution.route_generation', 'plugin_credential.generation',
        'plugin_credential.refresh_lease_token', 'realtime_subscription.cluster_node_id', 'schedule_creation.request_key', 'snowflake_id_worker.owner_token',
        'space_command_dispatch.command_key', 'space_creation.checkout_daemon_instance_id', 'space_creation.owner_token', 'space_creation.request_key',
        'space_rebuild_confirmation.token', 'storage_upload.cleanup_lease_token', 'system_identity.deployment_id', 'temp_upload.managed_entry_id',
        'user_cli_confirmation.request_id', 'workspace_checkpoint.daemon_instance_id'
    ] from information_schema.columns where table_schema = 'public' and udt_name in ('uuid', '_uuid')));

select 'matching FK column types: ' || fk.conname, src.atttypid = dst.atttypid
from pg_constraint fk cross join lateral unnest(fk.conkey, fk.confkey) cols(src_num, dst_num)
join pg_attribute src on src.attrelid = fk.conrelid and src.attnum = cols.src_num
join pg_attribute dst on dst.attrelid = fk.confrelid and dst.attnum = cols.dst_num
where fk.contype = 'f' and fk.connamespace = 'public'::regnamespace;

-- Match the leading expression, lookup order and partial predicates used by authorization attribution.
values ('turn authorization reference and turn outcome partial indexes',
    (select count(*) = 4 and bool_and(i.indisvalid and
        pg_get_expr(i.indpred, i.indrelid) = expected.predicate and
        (select array_agg(pg_get_indexdef(i.indexrelid, key_no, true) order by key_no)
         from generate_series(1, i.indnkeyatts) key_no) = expected.keys and
        (i.indnkeyatts <> 3 or (i.indoption[2] & 1) = 1))
     from (values
        ('idx_harness_entry_control_authorization'::regclass, 'harness_entry'::regclass,
            '(((kind)::text = ANY ((ARRAY[''TURN_START''::character varying, ''COMPACTION_START''::character varying, ''NATIVE_LAUNCH''::character varying, ''NATIVE_TERMINAL''::character varying])::text[])) AND ((payload ->> ''identity''::text) IS NOT NULL))',
            array['((payload ->> ''identity''::text)::bigint)']),
        ('idx_harness_entry_turn_end_start'::regclass, 'harness_entry'::regclass,
            '((kind)::text = ''TURN_END''::text)',
            array['(payload #>> ''{turnStartEntryId}''::text[])', 'session_id']),
        ('idx_harness_entry_compaction_end_start'::regclass, 'harness_entry'::regclass,
            '((kind)::text = ''COMPACTION_END''::text)',
            array['(payload #>> ''{compactionStartEntryId}''::text[])', 'session_id']),
        ('idx_harness_thread_command_control_authorization'::regclass, 'harness_thread_command'::regclass,
            '((applied_entry_id IS NULL) AND (cancelled_at IS NULL) AND ((payload ->> ''identity''::text) IS NOT NULL))',
            array['((payload ->> ''identity''::text)::bigint)'])
     ) expected(index_id, table_id, predicate, keys)
     join pg_index i on i.indexrelid = expected.index_id and i.indrelid = expected.table_id));

values ('pending parent join and open local turn partial indexes',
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
select expected.index_name || ' partial index', i.indisvalid and
    pg_get_expr(i.indpred, i.indrelid) = expected.predicate and
    (select array_agg(pg_get_indexdef(i.indexrelid, key_no, true) order by key_no)
     from generate_series(1, i.indnkeyatts) key_no) = expected.keys and
    not exists (select from unnest(i.indoption) as flags(option_bits) where option_bits <> 0)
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

values ('no legacy business columns', not exists (
    select from information_schema.columns where table_schema='public' and (
        (column_name='authorization_epoch' and table_name<>'user_account') or
        (table_name,column_name) in (('agent','use_project_skills'),('agent','allow_delegation'),
            ('space','default_for_user_id'),('space','archived_at'),('space_member','role'),
            ('space_folder','kind'),('space_session','group_id'),('workbench_tab','last_opened_at')))));
values ('account disable sequence is ordered without cycling',
    (select seqcache = 1 and seqincrement = 1 and not seqcycle
     from pg_sequence where seqrelid = 'account_disable_sequence'::regclass));

insert into user_account (id, username, password_hash, role) values
    (1, 'probe-owner', 'not-a-real-hash', 'USER'),
    (2, 'probe-other', 'not-a-real-hash', 'USER');
insert into provider (id, owner_user_id, name, kind, base_url) values
    (10, 1, 'primary', 'openai', 'https://provider.invalid'),
    (11, 2, 'primary', 'openai', 'https://provider.invalid');
values ('primary ID must be positive', $$update user_account set id=0 where id=1$$, '23514');
values ('foreign ID must be positive', $$update provider set owner_user_id=-1 where id=10$$, '23514');
values ('provider generated normalized name key',
    (select name_key = 'primary' from provider where id = 10));
values ('provider name is unique within owner',
    $$insert into provider(id,owner_user_id,name,kind)
      values(12,1,'PRIMARY','openai')$$,
    '23505');
values ('provider timeouts must be positive',
    $$update provider set model_call_timeout_millis=0 where id=10$$,
    '23514','ck_provider_timeouts');
values ('provider idle timeout must be positive',
    $$update provider set model_call_idle_timeout_millis=-1 where id=10$$,
    '23514','ck_provider_timeouts');
values ('provider retry status codes must not contain null',
    $$update provider set http_retry_status_codes=array[429,null] where id=10$$,
    '23514','ck_provider_http_retry_status_codes');
update provider set http_retry_status_codes=array[]::integer[] where id=10;
values ('provider empty retry status array stays distinct from null',
    (select http_retry_status_codes = array[]::integer[] from provider where id=10));
update provider set http_retry_status_codes=null where id=10;
insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values
    (20, 1, 'text', 'MODEL', 10, 'wire:model / opaque', '{}'),
    (21, 2, 'text', 'MODEL', 11, 'other-wire', '{}');
insert into model (id, owner_user_id, name, kind, config) values
    (22, 1, 'fallback', 'GROUP', '{}'),
    (27, 1, 'another-group', 'GROUP', '{}');
values ('MODEL requires provider and model config',
    $$insert into model(id,owner_user_id,name,kind,upstream_model_id,config)
      values(23,1,'bad','MODEL','wire','{}')$$,
    '23514', 'ck_model_shape');
values ('GROUP disallows model fields and requires object config',
    $$insert into model(id,owner_user_id,name,kind,provider_id,config)
      values(24,1,'bad-group','GROUP',10,'[]')$$,
    '23514');
values ('model provider must have same owner',
    $$insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)
      values(25,1,'foreign-provider','MODEL',11,'wire','{}')$$,
    '23503');
values ('model names share owner namespace across kinds',
    $$insert into model(id,owner_user_id,name,kind,config)
      values(26,1,'TEXT','GROUP','{}')$$,
    '23505');

insert into model_group_member(group_model_id, position, owner_user_id, member_model_id, variant) values
    (22, 0, 1, 20, 'default'),
    (22, 1, 1, 20, 'reasoning');
insert into model_group_cooldown(group_model_id, member_model_id, variant, group_version, cooldown_until)
    values(22, 20, 'default', 0, now() + interval '1 minute');
values ('group endpoint must have GROUP kind',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(20,2,1,20,'default')$$,
    '23503');
values ('group member cannot reference another owner or wrong kind',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(22,2,1,21,'default')$$,
    '23503');
values ('group member cannot reference GROUP kind as member',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(22,2,1,27,'group-member')$$,
    '23503', 'fk_model_group_member_model');
values ('cooldown requires an existing group-member variant',
    $$insert into model_group_cooldown(group_model_id,member_model_id,variant,group_version,cooldown_until)
      values(22,20,'missing',0,now()+interval '1 minute')$$,
    '23503', 'fk_model_group_cooldown_member');
values ('group member variant is unique per model',
    $$insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
      values(22,2,1,20,'default')$$,
    '23505');
values ('same model accepts distinct group-member variants',
    (select count(distinct variant) = 2
       from model_group_member where group_model_id = 22));
delete from model_group_member
    where group_model_id=22 and member_model_id=20 and variant='default';
values ('deleting a group member cascades its cooldown',
    not exists (select 1 from model_group_cooldown
      where group_model_id=22 and member_model_id=20 and variant='default'));

insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
    values(27,0,1,20,'default');
insert into model_group_cooldown(group_model_id,member_model_id,variant,group_version,cooldown_until)
    values(27,20,'default',0,now()+interval '1 minute');
delete from model where id=27;
values ('group deletion cascades members and cooldowns in one statement',
    not exists(select 1 from model_group_member where group_model_id=27)
    and not exists(select 1 from model_group_cooldown where group_model_id=27));

insert into environment(id,owner_user_id,name,registration_token_hash,config) values
    (40,1,'dev',null,'{}'),
    (41,2,'other',null,'{}'),
    (43,1,'agent-local',null,'{}'),
    (44,2,'agent-foreign',null,'{}');

insert into agent(id, owner_user_id, name, driver, default_model_id, system_prompt, environment_id, runtime) values
    (30, 1, 'builtin', 'builtin', 20, 'system', null, null),
    (31, 1, 'local', 'local', null, null, 43, 'pi'),
    (32, 2, 'foreign', 'local', null, null, 44, 'pi');
values ('Local requires an environment',
    $$insert into agent(id,owner_user_id,name,driver,runtime) values(33,1,'missing-env','local','pi')$$,
    '23514','ck_agent_environment_shape');
values ('Local environment must have the same owner',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values(33,1,'foreign-env','local',44,'pi')$$,
    '23503','fk_agent_environment');
values ('bound environment cannot be physically deleted',
    $$delete from environment where id=43$$, '23503','fk_agent_environment');
insert into agent_subagent(agent_id, subagent_id, owner_user_id)
    values(30, 31, 1);
values ('agent driver requires valid shape',
    $$insert into agent(id,owner_user_id,name,driver)
      values(33,1,'bad','builtin')$$,
    '23514');
values ('Builtin Agent cannot define local runtime fields',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id,runtime)
      values(33,1,'builtin-local-field','builtin',20,'pi')$$,
    '23514','ck_agent_config_shape');
values ('Local Agent cannot define builtin fields',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime,variant)
      values(33,1,'local-builtin-field','local',43,'pi','default')$$,
    '23514','ck_agent_config_shape');
values ('Local Agent requires a runtime',
    $$insert into agent(id,owner_user_id,name,driver,environment_id)
      values(33,1,'local-no-runtime','local',43)$$,
    '23514','ck_agent_config_shape');
values ('Agent tools cannot contain null elements',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id,tools)
      values(33,1,'null-tool','builtin',20,array['read',null])$$,
    '23514','ck_agent_tools_no_null');
values ('Agent launch arguments cannot contain null elements',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime,launch_args)
      values(33,1,'null-arg','local',43,'claude',array[null])$$,
    '23514','ck_agent_launch_args_no_null');
values ('Agent runtime uses only reviewed runtime IDs',
    $$insert into agent(id,owner_user_id,name,driver,environment_id,runtime)
      values(33,1,'bad-runtime','local',43,'unknown')$$,
    '23514','ck_agent_runtime');
insert into agent(id, owner_user_id, name, driver, default_model_id, variant, tools, deleted_at) values
    (35, 1, 'deleted-builtin', 'builtin', null, 'default', array['read'], current_timestamp);
insert into agent(id, owner_user_id, name, driver, environment_id, runtime, launch_args, deleted_at) values
    (36, 1, 'deleted-local', 'local', 43, 'claude', array['--verbose'], current_timestamp);
values ('agent default model must have same owner',
    $$insert into agent(id,owner_user_id,name,driver,default_model_id)
      values(34,2,'foreign-model','builtin',20)$$,
    '23503');
values ('subagent references stay within owner and cannot self-reference',
    $$insert into agent_subagent(agent_id,subagent_id,owner_user_id)
      values(30,32,1)$$,
    '23503');
values ('agent cannot reference itself as subagent',
    $$insert into agent_subagent(agent_id,subagent_id,owner_user_id)
      values(30,30,1)$$,
    '23514');

-- Environment/package and Environment/MCP owner equality is enforced by the service,
-- not by the two independent foreign keys on each binding.
insert into storage_blob(id,sha256,size_bytes,media_type,ref_count)
    values(700,repeat('7',64),1,'application/zip',1);
insert into skill_package(id,owner_user_id,name,repository,branch,commit_id,blob_id) values
    (701,1,'review','https://git.invalid/a','main',repeat('a',40),700),
    (702,2,'review','https://git.invalid/a','main',repeat('a',40),700),
    (703,1,'Review','https://git.invalid/b','dev',repeat('b',64),700);
values ('default package includes all skills', (select include_patterns=array['*'] from skill_package where id=701));
values ('one package per owner and repository',
    $$update skill_package set repository='https://git.invalid/a' where id=703$$,
    '23505','skill_package_owner_user_id_repository_key'),
    ('exact package name unique within owner', $$update skill_package set name='review' where id=703$$,
    '23505','skill_package_owner_user_id_name_key'),
    ('package keeps its blob', $$delete from storage_blob where id=700$$,'23503','skill_package_blob_id_fkey');
values ('reserved package name', $$update skill_package set name='builtin' where id=701$$,'23514'),
    ('fixed commit', $$update skill_package set commit_id='main' where id=701$$,'23514'),
    ('package variables object', $$update skill_package set env='[]' where id=701$$,'23514'),
    ('patterns nonempty', $$update skill_package set include_patterns='{}' where id=701$$,'23514'),
    ('patterns reject null', $$update skill_package set include_patterns=array['*',null] where id=701$$,'23514'),
    ('patterns bounded', $$update skill_package set include_patterns=array_fill('*'::text,array[129]) where id=701$$,'23514');
insert into mcp_server(id,owner_user_id,name,config) values (710,1,'a','{}'),(711,1,'b','{}'),(712,2,'a','{}');
values ('MCP config object', $$update mcp_server set config='[]' where id=710$$,'23514'),
    ('MCP name unique within owner', $$update mcp_server set name='a' where id=711$$,'23505');
insert into environment(id,owner_user_id,name,config) values(45,1,'package-host','{}');
insert into environment_skill_package(environment_id,skill_package_id,position) values(45,701,0),(45,703,1);
insert into environment_mcp_server(environment_id,mcp_server_id,position) values(45,710,0),(45,711,1);
values ('package positions distinct', $$update environment_skill_package set position=0 where skill_package_id=703$$,'23505'),
    ('MCP positions distinct', $$update environment_mcp_server set position=0 where mcp_server_id=711$$,'23505'),
    ('package installed once', $$insert into environment_skill_package(environment_id,skill_package_id,position) values(45,701,2)$$,'23505'),
    ('MCP installed once', $$insert into environment_mcp_server(environment_id,mcp_server_id,position) values(45,710,2)$$,'23505'),
    ('installed package retained', $$delete from skill_package where id=701$$,'23503'),
    ('installed MCP retained', $$delete from mcp_server where id=710$$,'23503');
update environment_skill_package set position=1 where skill_package_id=701;
update environment_skill_package set position=0 where skill_package_id=703;
set constraints all immediate;
set constraints all deferred;
values ('deferred package swap', (select array_agg(skill_package_id order by position)=array[703,701]::bigint[]
    from environment_skill_package where environment_id=45));

values ('environment daemon config must be object',
    $$insert into environment(id,owner_user_id,name,config)
      values(42,1,'array-config','[]')$$,
    '23514');

values ('system defaults use the Cloudflare public STUN server',
    (select config #> '{mux,stunUrls}' = '["stun:stun.cloudflare.com:3478"]'::jsonb from system_setting where id=1));
values ('system defaults keep the private destination allowlist empty',
    (select config #>> '{backendNetwork,allowedPrivateDestinations}' = '' from system_setting where id=1));
insert into system_identity(id,mux_static_key) values(1,decode(repeat('11',32),'hex'));
values ('Noise static key must have 32 bytes',
    $$update system_identity set mux_static_key=decode(repeat('00',31),'hex') where id=1$$,
    '23514','ck_system_identity_key_bytes');
values ('system_setting has no mux_static_key column',
    $$select mux_static_key from system_setting$$, '42703');
values ('system_identity initialization time is independent of settings',
    exists(select 1 from system_identity where id=1 and created_at >= (select created_at from system_setting where id=1)));
insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,expires_at)
    values(1,'probe.plugin',repeat('a',64),1,'CN',now()+interval '10 minutes');
values ('plugin auth attempt plugin id uses plugin format',
    $$insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,expires_at)
      values(2,'Bad_Plugin',repeat('b',64),1,'CN',now()+interval '10 minutes')$$,
    '23514','ck_plugin_auth_attempt_plugin_id');
values ('plugin auth attempt expires after creation',
    $$insert into plugin_auth_attempt(owner_user_id,plugin_id,nonce_hash,config_version,region,created_at,expires_at)
      values(2,'probe.plugin.two',repeat('c',64),1,'CN',now(),now())$$,
    '23514','ck_plugin_auth_attempt_expiry_order');

-- The service authenticates the grantor as owner, prevents self-sharing and
-- re-grants, normalizes duplicates and intersects permissions at execution.
insert into agent(id,owner_user_id,name,driver,default_model_id) values(714,1,'shared','builtin',20);
insert into agent_share(agent_id,user_id) values(30,2),(714,2);
insert into environment_share(environment_id,user_id) values(40,2),(45,2);
values ('agent defaults to READ', (select cli_permissions=array['READ'] from agent where id=714)),
    ('share defaults to READ', (select cli_permissions=array['READ'] from agent_share where agent_id=714));
values ('unique agent grant', $$insert into agent_share(agent_id,user_id) values(30,2)$$,'23505'),
    ('unique environment grant', $$insert into environment_share(environment_id,user_id) values(40,2)$$,'23505'),
    ('agent recipient exists', $$update agent_share set user_id=99 where agent_id=714$$,'23503'),
    ('environment recipient exists', $$update environment_share set user_id=99 where environment_id=45$$,'23503');
select target || ' permissions: ' || reason,
    format('update %I set cli_permissions=%s where %I=714',target,expr,key_column), state
from (values ('agent','id'),('agent_share','agent_id')) t(target,key_column)
cross join (values ('null array','null','23502'), ('null element','array[''READ'',null]','23514'),
    ('unknown','array[''ADMIN'']','23514'), ('case sensitive','array[''read'']','23514'),
    ('over eight','array_fill(''READ''::text,array[9])','23514')) p(reason,expr,state);
update agent set cli_permissions='{READ,COLLABORATE,ORGANIZE,MANAGE_AGENT,MANAGE_SCHEDULE,MANAGE_RESOURCE,SHARE,DELETE}' where id=714;
update agent_share set cli_permissions=(select cli_permissions from agent where id=714) where agent_id=714;
update agent_share set cli_permissions='{}' where agent_id=714;
update agent set cli_permissions='{}' where id=714;
delete from agent where id=714;
delete from environment where id=45;
values ('asset deletion clears its grants and installations only',
    not exists(select from agent_share where agent_id=714) and
    not exists(select from environment_share where environment_id=45) and
    not exists(select from environment_skill_package where environment_id=45) and
    not exists(select from environment_mcp_server where environment_id=45) and
    (select count(*)=2 from skill_package where id in (701,703)) and
    (select count(*)=2 from mcp_server where id in (710,711)));

insert into space(id,title,owner_user_id) values(50,'Probe space',1),(51,'Transfer',1),(52,'Second space',2);
insert into space_member(space_id,user_id) values(50,1),(50,2),(51,1),(51,2),(52,2);
set constraints all immediate;
set constraints all deferred;
values ('owner must join this space', $$update space set owner_user_id=1 where id=52$$,'23503','fk_space_owner'),
    ('owner cannot leave', $$delete from space_member where space_id=51 and user_id=1$$,'23503','fk_space_owner'),
    ('missing first membership', $$insert into space(id,title,owner_user_id) values(53,'orphan',1)$$,'23503','fk_space_owner');
update space set owner_user_id=2 where id=51;
delete from space_member where space_id=51 and user_id=1;
set constraints all immediate;
delete from space where id=51;
values ('empty space deletion cascades only its members', not exists(select from space_member where space_id=51)
    and (select count(*)=3 from space_member where space_id in (50,52)));
set constraints all deferred;

insert into space_folder(id,space_id,parent_id,name,position) values
    (60,50,null,'root-a',0),(61,50,null,'root-b',1),(62,50,60,'child',0),(70,52,null,'other',0);
values ('root positions distinct', $$update space_folder set position=0 where id=61$$,
        '23505','space_folder_space_id_parent_id_position_key'),
    ('child positions distinct', $$update space_folder set parent_id=60,position=0 where id=61$$,
        '23505','space_folder_space_id_parent_id_position_key'),
    ('parent in same space', $$update space_folder set parent_id=70 where id=61$$,
        '23503','space_folder_space_id_parent_id_fkey'),
    ('child blocks deletion', $$delete from space_folder where id=60$$,'23503','space_folder_space_id_parent_id_fkey'),
    ('folder blocks space deletion', $$delete from space where id=52$$,'23503','space_folder_space_id_fkey');
values ('folder cannot parent itself', $$update space_folder set parent_id=61 where id=61$$,'23514');
set constraints all deferred;
update space_folder set position = 1 where id = 60;
update space_folder set position = 0 where id = 61;
set constraints all immediate;
values ('folder sibling positions swap at root',
    (select count(*) = 2
        and bool_and(position = case when id=60 then 1 else 0 end)
     from space_folder where space_id=50 and parent_id is null));

insert into harness_session(id,title,created_at) values
    (70,'Session A',now()),(75,'Borrowed environment',now()),
    (72,'Session B',now()),(73,'Root session',now()),
    (74,'Spare session',now()),(76,'Session in second space',now());
insert into space_session(workspace_mode, space_id,folder_id,position,session_id,created_by_user_id,
    environment_id,cwd) values
    ('EXISTING',50,60,0,70,1,40,'/work/a'),
    ('EXISTING',50,60,1,72,1,40,'/work/b'),
    ('EXISTING',50,null,0,73,1,40,'/work'),
    ('EXISTING',50,null,1,75,2,40,'/borrowed'),
    ('EXISTING',52,70,0,76,2,41,'/other');
values ('deferred session position rejects duplicate',
    $$insert into space_session(workspace_mode, space_id,folder_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',50,60,0,74,1,40,'/work')$$,
    '23505', 'uk_space_session_position');
values ('placement requires a session',
    $$insert into space_session(workspace_mode, space_id,folder_id,position,created_by_user_id,environment_id,cwd)
      values('EXISTING',50,null,2,1,40,'/work')$$,
    '23502');
values ('session requires environment',
    $$update space_session set environment_id=null where session_id=70$$,
    '23502');
values ('existing session requires nonblank cwd',
    $$update space_session set cwd=null where session_id=70$$,
    '23514', 'ck_space_session_cwd');
values ('session requires workspace mode',
    $$insert into space_session(space_id,position,session_id,created_by_user_id,environment_id,cwd)
      values(52,9,74,1,40,'/other')$$,
    '23502');
values ('session rejects blank cwd',
    $$update space_session set cwd=' ' where session_id=70$$,
    '23514', 'ck_space_session_cwd');
values ('session can only belong to one space',
    $$insert into space_session(workspace_mode, space_id,folder_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',52,70,1,70,2,41,'/other')$$,
    '23505', 'pk_space_session');
values ('root session position rejects duplicate',
    $$insert into space_session(workspace_mode, space_id,folder_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',50,null,0,74,1,40,'/work')$$,
    '23505', 'uk_space_session_position');
values ('session folder must be in same space',
    $$insert into space_session(workspace_mode, space_id,folder_id,position,session_id,created_by_user_id,environment_id,cwd)
      values('EXISTING',50,70,2,74,1,40,'/work')$$,
    '23503', 'fk_space_session_folder');
set constraints all deferred;
update space_session set position = 1 where session_id = 70;
update space_session set position = 0 where session_id = 72;
update space_session set position = 1 where session_id = 73;
update space_session set position = 0 where session_id = 75;
set constraints all immediate;
values ('folder session positions swap together',
    (select count(*) = 2 and bool_and(position = case when session_id = 70 then 1 else 0 end)
     from space_session where space_id=50 and folder_id=60));
values ('root session positions swap',
    (select count(*) = 2 and bool_and(position = case when session_id = 75 then 0 else 1 end)
     from space_session where space_id=50 and folder_id is null));
values ('placed session blocks folder deletion', $$delete from space_folder where id=70$$,
    '23503','fk_space_session_folder');
values ('space member can borrow a shared owner environment',
    exists (select from space_session i
      join space_member m on (m.space_id,m.user_id) = (i.space_id,i.created_by_user_id)
      join environment_share s on (s.user_id,s.environment_id) = (m.user_id,i.environment_id)
      join environment e on e.id=s.environment_id
      where i.session_id=75 and m.user_id=2 and e.owner_user_id=1));
values ('referenced environment cannot be deleted',
    $$delete from environment where id=40$$,
    '23503', 'fk_space_session_environment');

-- Both NEW_SESSION (explicit environment/cwd) and continuation (source session/thread)
-- are constrained at the relational layer; agent is mandatory in either case.
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at) values
    (80,70,null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(81,70,null,80,repeat('a',64),'thread',
        81,null,'USER',null,'RUNNABLE',1,0,now(),now());
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at)
    values(86,76,null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(87,76,null,86,repeat('b',64),'other-space-thread',
        87,null,'USER',null,'RUNNABLE',1,0,now(),now());
values ('thread max output tokens must be positive',
    $$update harness_thread set max_output_tokens=0 where id=81$$,
    '23514', 'ck_harness_thread_max_output_tokens');
values ('non-compaction thread rejects max output tokens',
    $$update harness_thread set max_output_tokens=128 where id=81$$,
    '23514', 'ck_harness_thread_max_output_tokens');

insert into harness_session(id,title,created_at) values(901,'Managed session',now());
insert into space_session(space_id,folder_id,position,session_id,created_by_user_id,
    environment_id,cwd,workspace_mode)
    values(50,60,2,901,1,40,null,'MANAGED');
values ('managed session rejects cwd',
    $$update space_session set cwd='/managed' where session_id=901$$,
    '23514', 'ck_space_session_cwd');
insert into space_creation(space_id,actor_user_id,kind,scope_id,request_key,request_hash,session_id,thread_id,owner_token,lease_until,state)
    values(50,1,'SESSION',50,:uuid(901),repeat('d',64),902,904,
           '00000000-0000-0000-0000-000000000902',current_timestamp + interval '1 minute','PREPARING');
values ('creation reservation keeps its target',
    (select session_id = 902 and thread_id = 904 from space_creation
      where space_id=50 and actor_user_id=1 and kind='SESSION' and scope_id=50));
values ('terminal creation cannot retain lease',
    $$update space_creation set state='ACCEPTED' where thread_id=904$$,
    '23514', 'ck_space_creation_lease');
values ('preparing creation needs an owner',
    $$update space_creation set owner_token=null where thread_id=904$$,
    '23514', 'ck_space_creation_lease');
values ('checkout intent must identify the host generation',
    $$update space_creation set checkout_environment_id=40 where thread_id=904$$,
    '23514', 'ck_space_creation_checkout');
update space_creation set checkout_environment_id=999999,
    checkout_daemon_instance_id='00000000-0000-0000-0000-000000000904', checkout_current_files=false
    where thread_id=904;
values ('terminal creation cannot retain checkout intent',
    $$update space_creation set state='ACCEPTED', owner_token=null, lease_until=null where thread_id=904$$,
    '23514', 'ck_space_creation_checkout');
values ('creation digest not duplicated on placement',
    not exists(select from information_schema.columns where table_schema='public'
      and table_name='space_session' and column_name='request_hash'));
values ('creation reservation rejects mismatched request hash',
    $$insert into space_creation(space_id,actor_user_id,kind,scope_id,request_key,request_hash,session_id,thread_id,owner_token,lease_until,state)
      values(50,1,'SESSION',50,:uuid(901),repeat('e',64),903,905,
             '00000000-0000-0000-0000-000000000903',current_timestamp + interval '1 minute','PREPARING')$$,
    '23505');
values ('existing session rejects managed null cwd combination',
    $$update space_session set workspace_mode='MANAGED' where session_id=70$$,
    '23514', 'ck_space_session_cwd');
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at) values
    (902,901,null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
    values(903,901,null,902,repeat('c',64),'managed-root',
        903,null,'USER',null,'RUNNABLE',1,0,now(),now());
insert into space_thread_workspace(session_id,thread_id,cwd,initial_commit)
    values(901,903,'/managed/thread',repeat('a',40));
values ('thread workspace requires real commit SHA',
    $$insert into space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(901,903,'/managed/bad','not-a-sha')$$,
    '23514', 'ck_space_thread_workspace_commit');
values ('thread workspace only belongs to MANAGED session',
    $$insert into space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(70,81,'/work/a',repeat('b',40))$$,
    '23503', 'fk_space_thread_workspace_session');
values ('a session with a managed workspace cannot change mode',
    $$update space_session set workspace_mode='EXISTING',cwd='/existing' where session_id=901$$,
    '23503', 'fk_space_thread_workspace_session');
values ('a caller cannot override the managed mode on a workspace',
    $$update space_thread_workspace set workspace_mode='EXISTING' where thread_id=903$$,
    '428C9');
values ('thread workspace rejects cross-session thread',
    $$insert into space_thread_workspace(session_id,thread_id,cwd,initial_commit)
      values(901,81,'/managed/other',repeat('c',40))$$,
    '23503', 'fk_space_thread_workspace_thread');
-- The service checks space access and ownership of Agent and effective Environment
-- against schedule_creation.owner_user_id, including for existing branch targets.
insert into schedule_creation(schedule_id,owner_user_id,request_key,request_hash)
    values(90,1,:uuid(91),repeat('d',64)),(92,2,:uuid(91),repeat('2',64)),
          (94,1,:uuid(94),repeat('4',64)),(95,1,:uuid(95),repeat('5',64));
values ('schedule creation keys unique per owner',
    $$insert into schedule_creation(schedule_id,owner_user_id,request_key,request_hash)
      values(96,1,:uuid(91),repeat('4',64))$$,
    '23505','schedule_creation_owner_user_id_request_key_key');
insert into schedule(id,title,message,enabled,trigger,time_zone,target_kind,folder_id,agent_id,environment_id,workspace_mode,cwd)
    values(90,'new session','hello',true,'{}','UTC','NEW_SESSION',61,30,40,'EXISTING','/work');
insert into schedule(id,title,message,enabled,trigger,time_zone,target_kind,root_space_id,agent_id,environment_id,workspace_mode)
    values(92,'managed','hello',true,'{}','UTC','NEW_SESSION',50,32,44,'MANAGED');
insert into schedule(id,title,message,enabled,trigger,time_zone,target_kind,agent_id,session_id,thread_id)
    values(94,'continue session','continue',true,'{}','UTC','CONTINUE',30,901,903),
          (95,'branch session','branch',true,'{}','UTC','BRANCH',30,70,81);
values ('folder and root mutually exclusive across spaces', $$update schedule set root_space_id=52 where id=90$$,'23514','schedule_check1'),
    ('enabled requires target', $$update schedule set folder_id=null where id=90$$,'23514','schedule_check1'),
    ('root must exist', $$update schedule set root_space_id=99 where id=92$$,'23503','schedule_root_space_id_fkey'),
    ('folder must exist', $$update schedule set folder_id=99 where id=90$$,'23503','schedule_folder_id_fkey'),
    ('folder cannot disappear while referenced', $$delete from space_folder where id=61$$,'23503','schedule_folder_id_fkey');
update schedule set enabled=false,folder_id=null where id=90;
delete from space_folder where id=61;
values ('no implicit root after folder deletion', $$update schedule set enabled=true where id=90$$,'23514','schedule_check1');
update schedule set root_space_id=50,enabled=true where id=90;
values ('NEW_SESSION excludes source session and thread',
    $$update schedule set root_space_id=null,session_id=70,thread_id=81 where id=90$$,'23514','schedule_check2');
values ('CONTINUE requires a source thread',
    $$update schedule set enabled=false,thread_id=null where id=94$$,'23514','schedule_check');
values ('CONTINUE cannot override session binding',
    $$update schedule set environment_id=40, cwd='/work/a'
      where id=94$$, '23514', 'schedule_check2');
values ('BRANCH requires a source session',
    $$update schedule set session_id=null where id=95$$,'23514','schedule_check');
values ('schedule trigger must be an object',
    $$update schedule set trigger='[]'::jsonb where id=90$$,
    '23514', 'schedule_trigger_check');
values ('schedule time zone must not be blank',
    $$update schedule set time_zone='   ' where id=90$$,
    '23514', 'schedule_time_zone_check');
values ('schedule requires an agent', $$update schedule set agent_id=null where id=90$$,'23502');
values ('NEW_SESSION requires environment', $$update schedule set environment_id=null where id=90$$,'23514','schedule_check2'),
    ('EXISTING requires cwd', $$update schedule set cwd=null where id=90$$,'23514','schedule_check2'),
    ('NEW_SESSION requires mode', $$update schedule set workspace_mode=null where id=90$$,'23514','schedule_check2'),
    ('MANAGED excludes cwd', $$update schedule set cwd='/work' where id=92$$,'23514','schedule_check2'),
    ('CONTINUE excludes mode', $$update schedule set workspace_mode='EXISTING' where id=94$$,'23514','schedule_check2'),
    ('BRANCH excludes mode', $$update schedule set workspace_mode='MANAGED' where id=95$$,'23514','schedule_check2'),
    ('BRANCH excludes cwd', $$update schedule set cwd='/work' where id=95$$,'23514','schedule_check2'),
    ('BRANCH excludes environment', $$update schedule set environment_id=40 where id=95$$,'23514','schedule_check2'),
    ('BRANCH excludes folder', $$update schedule set session_id=null,thread_id=null,folder_id=60 where id=95$$,'23514','schedule_check2');
values ('Entry turn path count must be nonnegative',
    $$update harness_entry set path_turn_count = -1 where id = 80$$,
    '23514', 'ck_harness_entry_path_counts_nonnegative');
values ('Entry tool path count must be nonnegative',
    $$update harness_entry set path_tool_call_count = -1 where id = 80$$,
    '23514', 'ck_harness_entry_path_counts_nonnegative');
values ('schedule thread cannot cross spaces', $$update schedule set thread_id=87 where id=95$$,
    '23503','schedule_session_id_thread_id_fkey'),
    ('schedule blocks branch deletion', $$delete from harness_thread where id=903$$,
    '23503','schedule_session_id_thread_id_fkey'),
    ('schedule blocks placement removal', $$delete from space_session where session_id=70$$,
    '23503','schedule_session_id_fkey');
insert into schedule_run(id,schedule_id,occurrence_key,scheduled_at,outcome,output_thread_id)
    values(96,94,'first',now(),'SUBMITTED',903);
values ('occurrence unique per schedule',
    $$insert into schedule_run(id,schedule_id,occurrence_key,scheduled_at,outcome) values(97,94,'first',now(),'SKIPPED')$$,'23505');
update schedule set enabled=false,session_id=null,thread_id=null where id=94;
values ('cannot resume without branch', $$update schedule set enabled=true where id=94$$,'23514','schedule_check1');
insert into space_workspace_cleanup(thread_id,session_id,environment_id,cwd,last_session)
    select thread_id,session_id,40,cwd,true from space_thread_workspace where thread_id=903;
delete from harness_thread where id=903;
values ('thread workspace follows thread deletion', not exists(select from space_thread_workspace where session_id=901)),
    ('cleanup survives branch deletion', exists(select from space_workspace_cleanup where thread_id=903 and last_session)),
    ('run survives with cleared output', (select output_thread_id is null from schedule_run where id=96));
delete from schedule where id=94;
values ('schedule removal clears runs but preserves receipt', not exists(select from schedule_run where id=96)
    and exists(select from schedule_creation where schedule_id=94));
update schedule set enabled=false where id=92;
delete from space_member where space_id=50 and user_id=2;
values ('membership removal preserves direct grants', exists(select from agent_share where agent_id=30 and user_id=2)
    and exists(select from environment_share where environment_id=40 and user_id=2)),
    ('paused schedule retains creator after membership removal',
    (select c.owner_user_id=2 and not s.enabled from schedule s join schedule_creation c on c.schedule_id=s.id where s.id=92));

set constraints all deferred;
insert into workbench_tab(id,user_id,position,layout) values(1,1,0,'{}'),(2,1,1,'{}'),(3,2,0,'{}');
values ('unique tab position per user', $$update workbench_tab set position=0 where id=2$$,'23505'),
    ('object layout', $$update workbench_tab set layout='[]' where id=2$$,'23514'),
    ('positive version', $$update workbench_tab set version=0 where id=2$$,'23514'),
    ('nonblank title', $$update workbench_tab set title=' ' where id=2$$,'23514');
update workbench_tab set position=1 where id=1;
update workbench_tab set position=0 where id=2;
set constraints all immediate;
values ('user scoped tab swap', (select array_agg(id order by user_id,position)=array[2,1,3]::bigint[] from workbench_tab));

-- BLOB uploads and independently expiring host receipts.
insert into storage_upload(id,candidate_blob_id,filename,declared_media_type,declared_size_bytes,declared_sha256)
values(99,98,'blob.bin','application/octet-stream',1,repeat('9',64));
insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(100,:uuid(501),1,50,70,81,40,'/work/a','image.png','image/png',4,repeat('a',64),now()+interval '1 hour');
update temp_upload set consumed_at=now(), consumed_session_id=target_session_id, consumed_thread_id=target_thread_id, updated_at=current_timestamp where id=100;
values ('TEMP is expired at expires_at',
    $$update temp_upload set consumed_at=expires_at where id=100$$,
    '23514','ck_temp_upload_binding');
values ('TEMP target thread must belong to target session',
    $$insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
      values(102,:uuid(502),1,50,70,87,40,'/work/a','x','text/plain',0,repeat('a',64),now()+interval '1 hour')$$,
    '23503','fk_temp_upload_target_thread');
values ('TEMP target session and thread must be supplied together',
    $$insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,target_session_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
      values(103,:uuid(503),1,50,70,40,'/work/a','x','text/plain',0,repeat('a',64),now()+interval '1 hour')$$,
    '23514','ck_temp_upload_binding');
insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,creation_key_hash,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
    values(104,:uuid(504),1,50,repeat('b',64),40,'/new','file','text/plain',4,repeat('a',64),now()+interval '1 hour');
values ('a managed entry has only one receipt in the same environment',
    $$update temp_upload set managed_entry_id=:uuid(501) where id=104$$,
    '23505','uk_temp_upload_environment_entry');
values ('TEMP consumption timestamp requires consumed session ownership',
    $$update temp_upload set consumed_at=now() where id=104$$,
    '23514','ck_temp_upload_binding');

-- Removing the upload target or the consuming root cascades receipts independently of placement.
insert into harness_session(id,title,created_at) values(109,'Temp receipt session',now());
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count,created_at)
values(112,109,null,'ROOT','{}',0,0,now());
insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,
    root_thread_id,yolo_enabled_by_user_id,kind,max_output_tokens,execution_control,next_command_sequence,version,created_at,updated_at)
values(113,109,null,112,repeat('c',64),'temp-target',
    113,null,'USER',null,'RUNNABLE',1,0,now(),now());
values ('schedule cannot reference an unplaced session',
    $$update schedule set session_id=109,thread_id=113 where id=95$$,'23503','schedule_session_id_fkey');
-- TEMP receipts do not require placement. The service verifies their space scope.
insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,target_session_id,target_thread_id,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(110,:uuid(510),1,50,109,113,40,'/work','x','text/plain',0,repeat('d',64),now()+interval '1 hour');
insert into temp_upload(id,managed_entry_id,owner_user_id,space_id,creation_key_hash,consumed_session_id,consumed_thread_id,consumed_at,environment_id,cwd,filename,declared_media_type,size_bytes,sha256,expires_at)
values(114,:uuid(514),1,50,repeat('e',64),109,113,now(),40,'/new','y','text/plain',0,repeat('d',64),now()+interval '1 hour');
delete from harness_thread where id=113;
values ('target removal and consuming root deletion cascade receipts',
    not exists(select from temp_upload where id in (110,114)));
delete from harness_entry where id=112;
delete from harness_session where id=109;

-- Temp archives are owned by the exact Session/Blob reference, not the Temp receipt.
insert into storage_blob(id,sha256,size_bytes,media_type,ref_count) values
    (106,repeat('a',64),4,'image/png',2),
    (107,repeat('b',64),4,'image/png',1);
insert into session_blob_ref(session_id,blob_id) values
    (70,106),(70,107);
insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
    values(70,100,106);
values ('a session may archive each receipt only once, even to another blob',
    $$insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
      values(70,100,107)$$,
    '23505', 'pk_temp_upload_archive');
values ('an archive requires a blob reference in its own session',
    $$insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
      values(75,100,106)$$,
    '23503', 'fk_temp_upload_archive_ref');
values ('a blob is restricted while its session reference exists',
    $$delete from storage_blob where id=106$$,
    '23503', 'fk_session_blob_ref_blob');
-- A standalone Session isolates this FK from other Session dependents.
insert into harness_session(id,title,created_at) values(108,'Archive session',now());
insert into session_blob_ref(session_id,blob_id) values(108,106);
values ('a session is restricted while its blob reference exists',
    $$delete from harness_session where id=108$$,
    '23503', 'fk_session_blob_ref_session');
insert into temp_upload_archive(session_id,temp_upload_id,blob_id)
    values(108,100,106);
delete from session_blob_ref where session_id=70 and blob_id=106;
values ('deleting a session blob reference cascades only its own archive',
    not exists (select from temp_upload_archive where session_id=70
        and temp_upload_id=100) and
    exists (select from temp_upload_archive where session_id=108
        and temp_upload_id=100));

-- A completed local execution carries a frozen plan; terminal success requires a terminal entry.
insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,
    path_tool_call_count,created_at)
    values(82,70,80,'TURN_START','{"reason":"INPUT"}',1,0,now()),
          (83,70,82,'TURN_END','{}',1,0,now()),
          (88,76,86,'TURN_START','{"reason":"INPUT"}',1,0,now()),
          (89,76,88,'TURN_END','{}',1,0,now()),
          (92,70,83,'TURN_START','{"reason":"INPUT"}',2,0,now()),
          (93,70,92,'TURN_END','{}',2,0,now()),
          (94,70,93,'TURN_START','{"reason":"INPUT"}',3,0,now());
insert into harness_control_authorization(control_id,session_id,thread_id,actor_id,space_id,agent_id,
    agent_owner_id,driver_id,delegation_path)
values (9007199254740993,70,81,1,50,30,1,'builtin',array[9007199254740992,9223372036854775807]),
       (9007199254740992,70,81,1,50,30,1,'builtin',array[]::bigint[]);
values ('delegation path preserves exact IDs and ordering',
    (select delegation_path = array[9007199254740992,9223372036854775807]
        from harness_control_authorization where control_id=9007199254740993));
values ('delegation path rejects null elements',
    $$update harness_control_authorization set delegation_path=array[1,null]$$,
    '23514','ck_harness_control_authorization_delegation_path'),
       ('delegation path rejects zero',
    $$update harness_control_authorization set delegation_path=array[0]$$,
    '23514','ck_harness_control_authorization_delegation_path');
values ('nullable historical reference must be positive when present',
    $$update harness_control_authorization set environment_id=-1,environment_owner_id=1,cwd='/work'
      where control_id=9007199254740993$$, '23514','harness_control_authorization_environment_id_check');
update harness_entry set payload=payload || '{"identity":"9007199254740993"}' where id=82;
insert into harness_thread_command(thread_id,sequence,kind,payload,idempotency_key,request_hash)
    values(81,1,'USER_MESSAGE','{"identity":"9007199254740993"}',:uuid(1001),repeat('a',64));
values ('JSON string identity joins the exact bigint authorization in Entries and pending Commands',
    (select array_agg(a.control_id) = array[9007199254740993]
        from harness_entry e join harness_control_authorization a on a.control_id=(e.payload->>'identity')::bigint
        where e.kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH','NATIVE_TERMINAL'))
    and (select array_agg(a.control_id) = array[9007199254740993]
        from harness_thread_command c join harness_control_authorization a on a.control_id=(c.payload->>'identity')::bigint
        where c.applied_entry_id is null and c.cancelled_at is null));
insert into harness_thread_command(thread_id,sequence,kind,payload,key_kind,idempotency_key,request_hash)
    values(81,2,'USER_MESSAGE','{}','SUBAGENT_INPUT',:uuid(1001),repeat('b',64));
values ('matching external and internal keys cannot collide within one purpose',
    $$update harness_thread_command set key_kind='EXTERNAL' where thread_id=81 and sequence=2$$,
    '23505','uk_harness_thread_command_idempotency');
values ('unsupported purposes are rejected',
    $$update harness_thread_command set key_kind='ANY' where thread_id=81 and sequence=2$$,
    '23514','ck_harness_thread_command_key_kind');
values ('Entry identity rejects JSON number tokens',
    $$update harness_entry set payload='{"identity":9007199254740993}' where id=82$$,
    '23514','ck_harness_entry_control_identity'),
       ('Command identity rejects noncanonical text',
    $$update harness_thread_command set payload='{"identity":"01"}' where thread_id=81$$,
    '23514','ck_harness_thread_command_control_identity'),
       ('Command identity rejects text outside bigint range',
    $$update harness_thread_command set payload='{"identity":"9223372036854775808"}' where thread_id=81$$,
    '23514','ck_harness_thread_command_control_identity');
delete from harness_thread_command where thread_id=81 and sequence=1;

insert into local_execution(id,session_id,thread_id,launch_entry_id,terminal_entry_id,
    environment_id,plan,terminal_status)
    values(84,70,81,82,83,
        40,'{}','SUCCEEDED');
values ('local launch entry must belong to its session',
    $$insert into local_execution(id,session_id,thread_id,launch_entry_id,
      environment_id,plan)
      values(90,70,81,88,40,'{}')$$,
    '23503', 'fk_local_execution_launch');
insert into local_execution(id,session_id,thread_id,launch_entry_id,environment_id,plan)
    values(91,70,81,92,40,'{}');
values ('local terminal entry must belong to its session',
    $$update local_execution set terminal_entry_id=89,terminal_status='SUCCEEDED'
      where id=91$$,
    '23503', 'fk_local_execution_terminal');

values ('local last turn end entry must belong to its session',
    $$update local_execution set last_turn_end_entry_id=89
      where id=91$$,
    '23503', 'fk_local_execution_last_turn_end');

values ('terminal local execution requires terminal entry',
    $$insert into local_execution(id,session_id,thread_id,launch_entry_id,
      environment_id,plan,terminal_status)
      values(85,70,81,94,
        40,'{}','SUCCEEDED')$$,
    '23514', 'ck_local_execution_terminal');
values ('terminal entry must differ from launch entry',
    $$update local_execution set terminal_entry_id=launch_entry_id,terminal_status='CANCELLED'
      where id=91$$,
    '23514', 'ck_local_execution_terminal');
values ('local turn terminal status rejects UNKNOWN',
    $$update local_execution set terminal_status='UNKNOWN' where id=84$$,
    '23514', 'ck_local_execution_terminal');

-- The mutable journal must retain its object shape.
values ('local journal must be an object',
    $$update local_execution set journal='[]'::jsonb where id=91$$,
    '23514', 'local_execution_journal_check');

-- A logical turn and each concrete exit are independently recorded.
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,status,created_at)
    values(110,81,82,84,1,:uuid(109),
        'LOCAL_EXECUTION',null,40,'UNCONFIRMED',now()),
          (112,81,82,84,1,:uuid(109),
        'REMOTE',110,41,'UNCONFIRMED',now());
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,capability,status,created_at)
    values(113,81,82,113,1,:uuid(109),
        'JOB',null,40,'process.exec','UNCONFIRMED',now());
values ('job must not have a parent',
    $$update harness_execution_exit set parent_execution_id=110
      where execution_id=113$$,
    '23514', 'ck_harness_execution_exit_scope');
values ('job must have an environment',
    $$update harness_execution_exit set environment_id=null where execution_id=113$$,
    '23514', 'ck_harness_execution_exit_scope');
values ('job cannot claim a Studio exit',
    $$update harness_execution_exit set status='OWNER_EXITED',confirmed_at=now()
      where execution_id=113$$,
    '23514', 'ck_harness_execution_exit_evidence');
update harness_execution_exit set access_revoked_at=now(),
    status='ABANDONED',abandoned_at=now() where execution_id=113;
update harness_execution_exit set status='REMOTE_ACKNOWLEDGED',confirmed_at=now()
    where execution_id=113;
values ('job confirmation preserves abandonment and revocation',
    (select abandoned_at is not null and access_revoked_at is not null
        from harness_execution_exit where execution_id=113));
delete from harness_execution_exit where execution_id=113;
values ('execution turn association must reference an entry',
    $$update harness_execution_exit set turn_start_entry_id=999
      where execution_id=110$$,
    '23503', 'fk_harness_execution_exit_turn_start');
values ('an operation must retain its parent execution',
    $$update harness_execution_exit set parent_execution_id=null where execution_id=112$$,
    '23514', 'ck_harness_execution_exit_scope');
values ('logical terminal does not establish exit evidence',
    $$update harness_execution_exit set status='REMOTE_ACKNOWLEDGED' where execution_id=110$$,
    '23514', 'ck_harness_execution_exit_evidence');
update harness_execution_exit set access_revoked_at=now()
    where execution_id=110;
values ('access revocation leaves exit unconfirmed',
    (select status='UNCONFIRMED' and confirmed_at is null from harness_execution_exit
      where execution_id=110));
update harness_execution_exit set status='ABANDONED', abandoned_at=now() where execution_id=110;
update harness_execution_exit set status='REMOTE_ACKNOWLEDGED', confirmed_at=now() where execution_id=110;
values ('a confirmed exit preserves abandonment and does not settle children',
    (select status='REMOTE_ACKNOWLEDGED' and abandoned_at is not null from harness_execution_exit
      where execution_id=110) and
    (select count(*)=1 from harness_execution_exit where parent_execution_id=110
      and status='UNCONFIRMED'));

-- Both operation shapes extend a REMOTE exit fact. A COPY may publish on the initiating host.
insert into harness_execution_exit(execution_id,thread_id,turn_start_entry_id,invocation_id,
    attempt,owner_lease_token,kind,parent_execution_id,environment_id,status,created_at)
    values(113,81,82,84,1,:uuid(109),
        'REMOTE',110,40,'UNCONFIRMED',now());
insert into harness_env_operation_exit(execution_id,kind,source_execution_id,request_key,request_hash,
    control_id,copy_from_environment_id,receipt_environment_id,receipt_daemon_instance_id,probe_until,next_probe_at)
    values(112,'EXEC',110,:uuid(201),repeat('c',64),82,
        null,41,:uuid(114),now()+interval '1 hour',now()),
          (113,'COPY',110,:uuid(202),repeat('d',64),82,
        41,40,:uuid(115),now()+interval '1 hour',now());
values ('remote operation key is single use within its source execution',
    $$update harness_env_operation_exit set request_key=:uuid(201) where execution_id=113$$,
    '23505', 'uk_harness_env_operation_request');
values ('operation kind must be EXEC or COPY',
    $$update harness_env_operation_exit set kind='OTHER' where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_kind');
values ('EXEC forbids a copy source',
    $$update harness_env_operation_exit set copy_from_environment_id=receipt_environment_id
      where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_kind');
values ('COPY requires a copy source',
    $$update harness_env_operation_exit set copy_from_environment_id=null
      where execution_id=113$$,
    '23514', 'ck_harness_env_operation_exit_kind');
values ('COPY source and receipt environments must differ',
    $$update harness_env_operation_exit set copy_from_environment_id=receipt_environment_id
      where execution_id=113$$,
    '23514', 'ck_harness_env_operation_exit_kind');
values ('EXEC rejects COPY outcomes',
    $$update harness_env_operation_exit set outcome='COMPLETE' where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_outcome');
values ('COPY rejects EXEC outcomes',
    $$update harness_env_operation_exit set outcome='EXITED' where execution_id=113$$,
    '23514', 'ck_harness_env_operation_exit_outcome');
values ('pending EXEC forbids an exit code',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='NOT_STARTED'
    where execution_id in (112,113);
values ('NOT_STARTED EXEC forbids an exit code',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='COMPLETE' where execution_id=113;
values ('COPY forbids an exit code even with a terminal outcome',
    $$update harness_env_operation_exit set exit_code=0 where execution_id=113$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set outcome='EXITED', exit_code=0 where execution_id=112;
update harness_env_operation_exit set outcome='TERMINATED', exit_code=4294967295
    where execution_id=112;
values ('exit code cannot be negative',
    $$update harness_env_operation_exit set exit_code=-1 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_code');
values ('exit code cannot exceed uint32',
    $$update harness_env_operation_exit set exit_code=4294967296 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_code');
update harness_env_operation_exit set probe_attempt=4 where execution_id=112;
values ('probe attempt cannot be negative',
    $$update harness_env_operation_exit set probe_attempt=-1 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_probe');
values ('probe attempt cannot exceed four',
    $$update harness_env_operation_exit set probe_attempt=5 where execution_id=112$$,
    '23514', 'ck_harness_env_operation_exit_probe');
delete from harness_execution_exit where execution_id=112;
values ('deleting the exit fact cascades its operation exit',
    not exists (select from harness_env_operation_exit where execution_id=112) and
    exists (select from harness_env_operation_exit where execution_id=113));

-- A settled thread is removed as a set. The source fact may be visited before its remote child.
update harness_execution_exit set status='REMOTE_ACKNOWLEDGED', confirmed_at=now()
    where execution_id=113;
set constraints all deferred;
values ('an operation cannot keep a missing source execution',
    $$update harness_env_operation_exit set source_execution_id=999 where execution_id=113$$,
    '23503', 'fk_harness_env_operation_exit_source_execution');
delete from harness_execution_exit where thread_id=81;
set constraints all immediate;
values ('deleting the source and its remote exit also removes the operation',
    not exists (select from harness_execution_exit where execution_id in (110,113)) and
    not exists (select from harness_env_operation_exit where execution_id=113));

values ('plugin authorization cannot retain a verifier without bound state',
    $$update plugin_auth_attempt set verifier=repeat('v',43)
      where owner_user_id=1 and plugin_id='probe.plugin'$$,
    '23514', 'ck_plugin_auth_attempt_shape');
update plugin_auth_attempt set state_hash=repeat('c',64), verifier=repeat('v',43)
    where owner_user_id=1 and plugin_id='probe.plugin';
values ('plugin authorization terminal result cannot keep a verifier',
    $$update plugin_auth_attempt set outcome='SUCCEEDED'
      where owner_user_id=1 and plugin_id='probe.plugin'$$,
    '23514', 'ck_plugin_auth_attempt_shape');
update plugin_auth_attempt set claim_hash=repeat('d',64), verifier=null
    where owner_user_id=1 and plugin_id='probe.plugin';
update plugin_auth_attempt set outcome='SUCCEEDED', claim_hash=null
    where owner_user_id=1 and plugin_id='probe.plugin';
values ('plugin authorization receipt remains associated with the management handle',
    exists(select 1 from plugin_auth_attempt where owner_user_id=1 and plugin_id='probe.plugin'
      and nonce_hash is not null and state_hash is not null and outcome='SUCCEEDED'));

insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,status)
    values(1,'opencli','{}','STATIC_KEY','CONNECTED');
values ('static key credential cannot carry route region or refresh times',
    $$update plugin_credential set region='CN' where owner_user_id=1 and plugin_id='opencli'$$,
    '23514', 'ck_plugin_credential_auth_shape');
values ('interactive credential cannot schedule refresh without expiry',
    $$insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,next_refresh_at,status)
      values(1,'probe.oauth','{}','INTERACTIVE',now(),'CONNECTED')$$,
    '23514', 'ck_plugin_credential_auth_shape');
insert into plugin_credential(owner_user_id,plugin_id,payload,auth_kind,expires_at,next_refresh_at,status)
    values(1,'probe.deep','{}','INTERACTIVE',now()+interval '1 hour',now()+interval '10 minutes','CONNECTED');
values ('deep link credential rejects empty region',
    $$update plugin_credential set region='' where owner_user_id=1 and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
values ('deep link credential rejects whitespace-only region',
    $$update plugin_credential set region='   ' where owner_user_id=1 and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
values ('deep link credential rejects padded region',
    $$update plugin_credential set region=' CN ' where owner_user_id=1 and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_shape');
values ('plugin credential auth kind is closed to existing policies',
    $$update plugin_credential set auth_kind='OAUTH2' where owner_user_id=1 and plugin_id='probe.deep'$$,
    '23514', 'ck_plugin_credential_auth_kind');
values ('join requires a parent thread',
    $$insert into harness_thread_join(invocation_id,child_thread_id,source_command_sequence,title,delivery)
      values(900,901,1,'Child','NOTIFY_PARENT')$$,
    '23502');
values ('media processing timeout defaults to 30 seconds',
    (select config #> '{storageMedia,mediaProcessTimeoutMillis}' = '30000'::jsonb
     from system_setting where id = 1));
