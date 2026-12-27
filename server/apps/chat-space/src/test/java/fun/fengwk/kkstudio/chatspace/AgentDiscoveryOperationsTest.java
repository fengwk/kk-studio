package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class AgentDiscoveryOperationsTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID SESSION = UUID.randomUUID();
  private static final UUID ENV = UUID.randomUUID();

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ChatSpaceShares shares = mock(ChatSpaceShares.class);
  private final SpaceDirectoryInputs directory = mock(SpaceDirectoryInputs.class);
  private final AgentService agents = mock(AgentService.class);
  private final AgentAccessQuery agentAccess = mock(AgentAccessQuery.class);
  private final AgentListOperation list =
      new AgentListOperation(access, shares, directory, agents, JSON);
  private final AgentInspectOperation inspect =
      new AgentInspectOperation(access, agentAccess, agents, JSON);
  private final Execution execution =
      new Execution(UUID.randomUUID(), ACTOR, SESSION, UUID.randomUUID(), SPACE, ENV, "/work");
  private final Placement placement = new Placement(SPACE, ENV, "/work");

  @Test
  void pagesAgentsBySpaceBoundKeysetAndRechecksEligibility() throws Exception {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    UUID sharedId = UUID.randomUUID();
    when(shares.sharedAgents(ACTOR, SPACE)).thenReturn(List.of(sharedId));
    List<AgentSharedProjection.Key> keys = new ArrayList<>();
    for (int i = 0; i < 101; i++) {
      keys.add(new AgentSharedProjection.Key(i % 2 == 0 ? ACTOR : UUID.randomUUID(), uuid(i + 1)));
    }
    when(directory.agentPage(eq(ACTOR), eq(List.of(sharedId)), any(), eq(101)))
        .thenAnswer(
            inv -> {
              UUID after = inv.getArgument(2);
              if (after == null) {
                return keys;
              }
              return keys.stream().filter(k -> k.id().compareTo(after) > 0).limit(101).toList();
            });
    when(agents.sharedProjections(any()))
        .thenAnswer(
            inv -> {
              List<AgentSharedProjection.Key> requested = inv.getArgument(0);
              return requested.stream().map(this::projection).toList();
            });
    when(access.canUseAgent(eq(ACTOR), any(), eq(SPACE))).thenReturn(true);
    when(access.canUseAgent(ACTOR, keys.get(0).id(), SPACE)).thenReturn(false);

    var first = JSON.readTree(list.execute(execution, List.of()).getResultJson());

    assertEquals(99, first.path("items").size());
    assertFalse(first.path("items").get(0).has("systemPrompt"));
    assertFalse(first.path("items").get(0).has("launchArgs"));
    String cursor = first.path("nextCursor").asString();
    assertEquals(SPACE + ":" + keys.get(99).id(), cursor);
    verify(directory).agentPage(ACTOR, List.of(sharedId), null, 101);
  }

  @Test
  void rejectsCrossSpaceAndMalformedCursorsBeforeQuerying() {
    for (List<String> bad :
        List.of(
            List.of("--cursor", "bad"),
            List.of("--cursor", UUID.randomUUID() + ":" + UUID.randomUUID()),
            List.of("--cursor", SPACE + ":not-a-uuid"),
            List.of("--cursor", SPACE.toString().toUpperCase() + ":" + UUID.randomUUID()),
            List.of("--cursor"),
            List.of("--space", SPACE.toString()),
            List.of("--cursor", "x".repeat(129)))) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          list.execute(execution, bad).getErrorCode());
    }
    verifyNoInteractions(shares, directory, agents);
  }

  @Test
  void listRechecksPlacementBeforeReturning() {
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(placement), Optional.empty());
    when(shares.sharedAgents(ACTOR, SPACE)).thenReturn(List.of());
    when(directory.agentPage(ACTOR, List.of(), null, 101)).thenReturn(List.of());

    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN, list.execute(execution, List.of()).getErrorCode());
  }

  @Test
  void inspectRequiresSameSpaceEligibilityAndReturnsOnlySharedProjection() throws Exception {
    UUID target = UUID.randomUUID();
    UUID owner = UUID.randomUUID();
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    when(access.canUseAgent(ACTOR, target, SPACE)).thenReturn(true, true);
    when(agentAccess.activeOwners(List.of(target))).thenReturn(Map.of(target, owner));
    when(agents.sharedProjections(List.of(new AgentSharedProjection.Key(owner, target))))
        .thenReturn(List.of(projection(new AgentSharedProjection.Key(owner, target))));

    var result = inspect.execute(execution, List.of(target.toString()));

    assertTrue(result.hasResultJson());
    var node = JSON.readTree(result.getResultJson());
    assertEquals(target.toString(), node.path("id").asString());
    assertEquals("local", node.path("driver").asString());
    assertFalse(node.has("systemPrompt"));
    assertFalse(node.has("launchArgs"));
  }

  @Test
  void inspectHidesForeignOrRevokedAgentsAndRejectsBadIds() {
    UUID target = UUID.randomUUID();
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    when(access.canUseAgent(ACTOR, target, SPACE)).thenReturn(false);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        inspect.execute(execution, List.of(target.toString())).getErrorCode());
    verifyNoInteractions(agentAccess, agents);

    for (List<String> bad :
        List.<List<String>>of(List.of(), List.of("bad"), List.of(target.toString(), "extra"))) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          inspect.execute(execution, bad).getErrorCode());
    }
  }

  private AgentSharedProjection projection(AgentSharedProjection.Key key) {
    return new AgentSharedProjection(
        key.ownerId(), key.id(), "agent", "desc", "local", null, "claude", null, null);
  }

  private static UUID uuid(int value) {
    return new UUID(0L, value);
  }
}
