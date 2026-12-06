package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.builtin.model.ModelRequestMaterializer;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpecJsonCodec;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.platform.catalog.definition.CatalogAgentSnapshotAdapter;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseTurnResolver;
import fun.fengwk.kkstudio.platform.harness.thread.command.LiveTurnPlan;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PostgreSQL 上的已冻结调用不应跟随模型目录的后续变更。 */
class FrozenModelCachePostgresIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DatabaseTurnResolver resolver;
  @Autowired private CatalogAgentSnapshotAdapter agentSnapshots;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void inFlightInvocationRetainsFrozenVariantAfterModelConfigChanges() {
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    UUID turnId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID ownerUserId = UUID.randomUUID();
    UUID providerId = UUID.randomUUID();
    UUID modelId = UUID.randomUUID();
    UUID agentId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role)"
            + " values (?, ?, 'test', 'USER')",
        ownerUserId,
        "frozen-model-cache-" + ownerUserId.toString().substring(0, 8));
    jdbc.update(
        "insert into provider (id, owner_user_id, name, provider_type, base_url, config)"
            + " values (?, ?, 'cache-provider', 'openai', 'https://example.invalid/v1', '{}'::jsonb)",
        providerId,
        ownerUserId);
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, model_id, config)"
            + " values (?, ?, 'cache-model', 'MODEL', ?, 'wire-model', ?::jsonb)",
        modelId,
        ownerUserId,
        providerId,
        config("SHORT"));
    jdbc.update(
        "insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt, config)"
            + " values (?, ?, 'cache-agent', 'builtin', ?, 'system',"
            + " '{\"tools\":[],\"skills\":[],\"subagents\":[],\"variant\":\"default\"}'::jsonb)",
        agentId,
        ownerUserId,
        modelId);

    TurnIdentity firstIdentity = snapshot(agentId, ownerUserId, turnId, rootId);
    BranchSettings settings = firstIdentity.agent().settings();
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    Entry root = new Entry(rootId, session, null, new RootPayload(settings), now);
    Entry firstStart = turnStart(firstIdentity, thread, session, now);
    EntryPath path = new EntryPath(List.of(root, firstStart));
    ModelRequestSpec frozen =
        assertInstanceOf(LiveTurnPlan.Planned.class, resolver.planLive(thread, session, path))
            .spec();
    assertEquals(PromptCacheRetention.SHORT, frozen.variant().promptCacheRetention());

    // Persist the accepted invocation before changing the catalog, then read its durable snapshot.
    jdbc.update(
        "insert into harness_session (id,name,created_at) values (?, 'cache', now())", session);
    jdbc.update(
        "insert into harness_entry (id,session_id,entry_type,payload,path_turn_count,path_tool_call_count,created_at)"
            + " values (?,?,'ROOT','{}'::jsonb,0,0,now())",
        rootId,
        session);
    jdbc.update(
        "insert into harness_entry (id,session_id,parent_entry_id,entry_type,payload,path_turn_count,path_tool_call_count,created_at)"
            + " values (?,?,?,'TURN_START','{\"reason\":\"INPUT\"}'::jsonb,1,0,now())",
        turnId,
        session,
        rootId);
    jdbc.update(
        "insert into harness_thread (id,session_id,head_entry_id,creation_request_hash,name,"
            + "root_thread_id,kind,constraints,execution_control,next_command_sequence,"
            + "version,created_at,updated_at) values (?,?,?,repeat('a',64),'cache',?,'USER',"
            + "'{\"maxOutputTokens\":null,\"allowAutoCompaction\":true}'::jsonb,"
            + "'RUNNABLE',1,0,now(),now())",
        thread,
        session,
        turnId,
        thread);
    ModelRequestSpecJsonCodec codec = new ModelRequestSpecJsonCodec();
    jdbc.update(
        "insert into builtin_model_invocation (id,thread_id,turn_start_entry_id,"
            + "request_head_entry_id,request_spec,status,attempt,failed_attempts,created_at,updated_at)"
            + " values (?,?,?,?,?::jsonb,'RUNNING',1,'[]'::jsonb,now(),now())",
        invocationId,
        thread,
        turnId,
        turnId,
        codec.encode(frozen));
    // Updating the real Catalog row causes the next production snapshot to capture LONG.
    jdbc.update(
        "update model set config = ?::jsonb, version = version + 1 where id = ?",
        config("LONG"),
        modelId);
    // Plan a different turn while the original invocation is still in flight.
    UUID nextThread = UUID.randomUUID();
    TurnIdentity nextIdentity = snapshot(agentId, ownerUserId, UUID.randomUUID(), rootId);
    EntryPath nextPath =
        new EntryPath(
            List.of(root, turnStart(nextIdentity, nextThread, session, now.plusSeconds(1))));

    ModelRequestSpec durable =
        codec.decode(
            jdbc.queryForObject(
                "select request_spec::text from builtin_model_invocation where id = ?",
                String.class,
                invocationId));
    assertEquals(frozen.variant(), durable.variant());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, session.toString()),
        new ModelRequestMaterializer().materialize(path, durable).cacheControl());
    ModelRequestSpec next =
        assertInstanceOf(
                LiveTurnPlan.Planned.class, resolver.planLive(nextThread, session, nextPath))
            .spec();
    assertEquals(PromptCacheRetention.LONG, next.variant().promptCacheRetention());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.LONG, session.toString()),
        new ModelRequestMaterializer().materialize(nextPath, next).cacheControl());
  }

  private TurnIdentity snapshot(UUID agentId, UUID actorId, UUID turnId, UUID acceptedHeadId) {
    TurnIdentity.AgentSnapshot agent =
        new TransactionTemplate(transactionManager)
            .execute(status -> agentSnapshots.resolve(agentId, null));
    return new TurnIdentity(turnId, actorId, agent, null, "{}", acceptedHeadId);
  }

  private static Entry turnStart(
      TurnIdentity identity, UUID threadId, UUID sessionId, Instant now) {
    return new Entry(
        identity.turnId(),
        sessionId,
        identity.acceptedHeadEntryId(),
        new TurnStartPayload(
            TurnStartReason.INPUT,
            identity.agent().settings(),
            threadId,
            null,
            null,
            null,
            null,
            null,
            identity),
        now);
  }

  private static String config(String retention) {
    return "{\"limit\":{\"context\":32768,\"output\":4096},"
        + "\"abilities\":{\"tools\":false,\"reasoning\":false,\"inputModalities\":[\"TEXT\"]},"
        + "\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\","
        + "\"promptCacheRetention\":\""
        + retention
        + "\"}]}";
  }
}
