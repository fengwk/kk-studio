package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.AGENT_ID;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Child;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Ticket;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A subagent cancelled before its first turn has no turn identity but still names its Agent. */
class PostgresqlCancelledChildAgentNameTest {

  @Test
  void namesTheCurrentAgentFromBranchSettings() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    var jdbc = new JdbcTemplate(dataSource);
    UUID actor = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
        actor);
    UUID environment = UUID.randomUUID();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, 'host', '{}'::jsonb)",
        environment,
        actor);
    jdbc.update(
        "insert into agent (id, owner_user_id, name, driver, environment_id, runtime) values (?, ?, 'reviewer', 'local', ?, 'claude')",
        AGENT_ID,
        actor,
        environment);
    var runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, preparation, json) -> null),
            () -> new CompactionConfig(20_000));
    var parent = seedThreadBaseline(store);
    UUID childThread = UUID.randomUUID();
    var identity =
        new TurnIdentity(
            UUID.randomUUID(),
            actor,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, actor, "builtin"),
            null,
            List.of(),
            parent.rootEntryId(),
            0);
    var prompt =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                AgentMessage.user("child work"), identity, null, null, null),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    AgentMessage.user("child work"), identity, null, null, null)));
    SpawnTestSupport.acceptAndJoin(
        runtime,
        new Child(UUID.randomUUID(), childThread, parent.threadId(), List.of(prompt)),
        branchSettings(),
        Ticket.task(
            UUID.randomUUID(),
            parent.threadId(),
            parent.rootEntryId(),
            "c".repeat(64),
            "reviewer",
            5,
            3,
            3,
            3),
        AcceptancePreflight.IDENTITY);

    runtime.stopRoot(parent.threadId());

    var catalog =
        new HarnessResponseCatalog(
            new AgentAccessQuery(JdbcClient.create(dataSource)),
            mock(ModelRepository.class),
            new HarnessThreadTreeActorQuery(JdbcClient.create(dataSource)),
            new ModelRuntimeConfigParser(JsonMapper.builder().build()),
            new ModelGroupConfigCodec(JsonMapper.builder().build()));
    var snapshot = runtime.getThreadSnapshot(parent.threadId());

    var lookup =
        catalog.lookup(List.of(), snapshot.entrySlice().entries(), List.of(childThread), List.of());
    assertEquals("reviewer", lookup.childAgentName(childThread));
    var notification =
        HarnessRuntimeResponseMapper.toSnapshotDto(snapshot, Map.of(), lookup).getEntries().stream()
            .filter(entry -> entry.getEntryType().name().equals(EntryType.NOTIFICATION.name()))
            .findFirst()
            .orElseThrow();
    assertEquals("reviewer", notification.getPayload().path("job").path("agent").asString(null));

    // The name is resolved from the latest Agent row, and a deleted Agent stays unnamed.
    jdbc.update("update agent set name = 'auditor' where id = ?", AGENT_ID);
    assertEquals(
        "auditor",
        catalog
            .lookup(List.of(), List.of(), List.of(childThread), List.of())
            .childAgentName(childThread));
    jdbc.update("update agent set deleted_at = current_timestamp where id = ?", AGENT_ID);
    assertNull(
        catalog
            .lookup(List.of(), List.of(), List.of(childThread), List.of())
            .childAgentName(childThread));
  }
}
