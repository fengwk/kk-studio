package fun.fengwk.kkstudio.platform.harness.model;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.model.ModelRequestMaterializer;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpecJsonCodec;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.GrantKey;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.GrantKind;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.HarnessPostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseTurnResolver;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import javax.sql.DataSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** PostgreSQL 上的已冻结调用不应跟随模型目录的后续变更。 */
class FrozenModelCachePostgresIntegrationTest extends HarnessPostgresSpringTestSupport {

  private static final Long SPACE = 999L;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private SpaceRelations relations;
  @Autowired private DatabaseTurnResolver resolver;
  @Autowired private AgentRuntimeReader agentSnapshots;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private DataSource dataSource;
  @Autowired private PostgresNotificationBus notificationBus;

  @Test
  void inFlightInvocationRetainsFrozenVariantAfterModelConfigChanges() {
    Long session = nextTestId();
    Long thread = nextTestId();
    Long invocationId = nextTestId();
    Long ownerUserId = nextTestId();
    Long providerId = nextTestId();
    Long modelId = nextTestId();
    Long agentId = nextTestId();
    jdbc.update(
        "insert into user_account (id, username, password_hash, role)"
            + " values (?, ?, 'test', 'USER')",
        ownerUserId,
        "frozen-model-cache-" + ownerUserId);
    jdbc.update(
        "insert into provider (id, owner_user_id, name, kind, base_url)"
            + " values (?, ?, 'cache-provider', 'openai', 'https://example.invalid/v1')",
        providerId,
        ownerUserId);
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values (?, ?, 'cache-model', 'MODEL', ?, 'wire-model', ?::jsonb)",
        modelId,
        ownerUserId,
        providerId,
        config("SHORT"));
    jdbc.update(
        "insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt, variant)"
            + " values (?, ?, 'cache-agent', 'builtin', ?, 'system', 'default')",
        agentId,
        ownerUserId,
        modelId);

    HarnessStore store =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactionManager, () -> nextTestId(), notificationBus);
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new BuiltinAgentDriver(resolver, mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    // The Platform test host supplies the ChatSpace relation port, not the ChatSpace application.
    var member = new GrantKey(GrantKind.MEMBER, SPACE, ownerUserId);
    long epoch = jdbc.queryForObject("select nextval('studio_authorization_epoch')", Long.class);
    when(relations.grantEpochs(Set.of(member))).thenReturn(Map.of(member, epoch));
    EntryPath path = admit(runtime, store, session, thread, agentId, ownerUserId);
    ModelRequestSpec frozen =
        store.transaction(
            tx ->
                assertInstanceOf(
                        TurnResolver.Resolved.class, resolver.resolve(thread, session, path, null))
                    .spec());
    assertEquals(PromptCacheRetention.SHORT, frozen.variant().promptCacheRetention());

    // Persist the accepted invocation before changing the catalog, then read its durable snapshot.
    store.transaction(
        tx -> {
          tx.entries().insert(path.head());
          return null;
        });
    Long turnStartEntryId = path.head().id();
    ModelRequestSpecJsonCodec codec = new ModelRequestSpecJsonCodec();
    jdbc.update(
        "insert into builtin_model_invocation (id,thread_id,turn_start_entry_id,"
            + "request_head_entry_id,request_spec,status,attempt,failed_attempts,created_at,updated_at)"
            + " values (?,?,?,?,?::jsonb,'RUNNING',1,'[]'::jsonb,now(),now())",
        invocationId,
        thread,
        turnStartEntryId,
        turnStartEntryId,
        codec.encode(frozen));
    // Updating the real Catalog row causes the next production snapshot to capture LONG.
    jdbc.update(
        "update model set config = ?::jsonb, version = version + 1 where id = ?",
        config("LONG"),
        modelId);
    // Resolve a different admitted turn while the original invocation is still in flight.
    Long nextThread = nextTestId();
    Long nextSession = nextTestId();
    EntryPath nextPath = admit(runtime, store, nextSession, nextThread, agentId, ownerUserId);

    ModelRequestSpec durable =
        codec.decode(
            jdbc.queryForObject(
                "select request_spec::text from builtin_model_invocation where id = ?",
                String.class,
                invocationId));
    assertEquals(frozen.variant(), durable.variant());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, session),
        new ModelRequestMaterializer().materialize(path, durable).cacheControl());
    ModelRequestSpec next =
        store.transaction(
            tx ->
                assertInstanceOf(
                        TurnResolver.Resolved.class,
                        resolver.resolve(nextThread, nextSession, nextPath, null))
                    .spec());
    assertEquals(PromptCacheRetention.LONG, next.variant().promptCacheRetention());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.LONG, nextSession),
        new ModelRequestMaterializer().materialize(nextPath, next).cacheControl());

    // A frozen model configuration does not confer permission to plan another call.
    when(relations.grantEpochs(Set.of(member))).thenReturn(Map.of());
    var denied = store.transaction(tx -> resolver.resolve(nextThread, nextSession, nextPath, null));
    assertEquals(
        "Turn authorization revoked",
        assertInstanceOf(TurnResolver.Rejected.class, denied).error().message());
  }

  private EntryPath admit(
      HarnessRuntime runtime,
      HarnessStore store,
      Long sessionId,
      Long threadId,
      Long agentId,
      Long actorId) {
    AgentRuntime agent =
        new TransactionTemplate(transactionManager)
            .execute(status -> agentSnapshots.resolve(agentId, null));
    runtime.createSession(
        sessionId,
        threadId,
        "cache",
        new BranchSettings(agent.agentId(), agent.executionOverride()),
        new OpeningTurn(
            actorId,
            UUID.randomUUID(),
            agent.executionOverride(),
            AgentMessage.user("Cache test"),
            AgentRuntimeAdapter.ref(agent),
            null,
            SPACE,
            null),
        ignored -> {},
        AcceptancePreflight.IDENTITY);
    TurnIdentity identity = runtime.findActiveTurn(threadId).orElseThrow();
    return store.transaction(
        tx -> {
          Entry root = tx.entries().findRoot(sessionId).orElseThrow();
          Entry candidate =
              new Entry(
                  tx.nextId(),
                  sessionId,
                  root.id(),
                  TurnStartPayload.execution(
                      TurnStartReason.INPUT,
                      new BranchSettings(identity.agent().agentId(), null),
                      threadId,
                      identity),
                  tx.now());
          return new EntryPath(List.of(root, candidate));
        });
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
