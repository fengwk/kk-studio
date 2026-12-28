package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

class AgentDiscoveryOperationsTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID SESSION = UUID.randomUUID();
  private static final UUID CHILD_SESSION = UUID.randomUUID();
  private static final UUID ENV = UUID.randomUUID();

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ChatSpaceShares shares = mock(ChatSpaceShares.class);
  private final SpaceDirectoryInputs directory = mock(SpaceDirectoryInputs.class);
  private final AgentService agents = mock(AgentService.class);
  private final AgentAccessQuery agentAccess = mock(AgentAccessQuery.class);
  private static final UUID ROOT = UUID.randomUUID();
  private final ThreadWorkspaces workspaces =
      threadId ->
          ROOT.equals(threadId)
              ? Optional.of(
                  new ThreadWorkspaces.Directory(SESSION, ENV, WorkspaceMode.MANAGED, "/work"))
              : Optional.empty();
  private final AgentListOperation list =
      new AgentListOperation(access, workspaces, shares, directory, agents, JSON);
  private final AgentInspectOperation inspect =
      new AgentInspectOperation(access, workspaces, agentAccess, agents, JSON);
  private final Execution execution =
      new Execution(UUID.randomUUID(), ACTOR, CHILD_SESSION, SESSION, ROOT, SPACE, ENV, "/work");
  private final Placement placement = new Placement(SPACE, ENV, "/session");

  @Test
  void sessionDirectoryCannotSubstituteForManagedBranchDirectory() {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    var stale =
        new Execution(
            UUID.randomUUID(), ACTOR, CHILD_SESSION, SESSION, ROOT, SPACE, ENV, "/session");
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN, list.execute(stale, List.of()).getErrorCode());
    verifyNoInteractions(shares, directory, agents);
  }

  @Test
  void internalChildUsesPublicRootPlacementWithoutReadingChildSessionPlacement() {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    assertTrue(AgentDiscoverySupport.hasPlacement(execution, access, workspaces));
    verify(access, never()).visiblePlacement(ACTOR, CHILD_SESSION);
  }

  @Test
  void mergesBoundedOwnedAndSharedSourcesWithBatchAuthorizationAndNoPerItemQueries()
      throws Exception {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    List<AgentSharedProjection.Key> ownedAll =
        IntStream.rangeClosed(1, 60)
            .mapToObj(i -> new AgentSharedProjection.Key(ACTOR, uuid(i)))
            .toList();
    List<AgentSharedProjection.Key> sharedAll = new ArrayList<>();
    for (int i = 51; i <= 160; i++) {
      sharedAll.add(new AgentSharedProjection.Key(i <= 60 ? ACTOR : OTHER, uuid(i)));
    }
    Comparator<UUID> order = UuidOrder.COMPARATOR;
    when(directory.ownedAgentPage(eq(ACTOR), any(), eq(101)))
        .thenAnswer(
            inv -> {
              UUID after = inv.getArgument(1);
              return ownedAll.stream()
                  .filter(k -> after == null || order.compare(k.id(), after) > 0)
                  .sorted(Comparator.comparing(AgentSharedProjection.Key::id, order))
                  .limit(101)
                  .toList();
            });
    when(shares.sharedAgentPage(eq(ACTOR), eq(SPACE), any(), eq(101)))
        .thenAnswer(
            inv -> {
              UUID after = inv.getArgument(2);
              return sharedAll.stream()
                  .filter(k -> after == null || order.compare(k.id(), after) > 0)
                  .sorted(Comparator.comparing(AgentSharedProjection.Key::id, order))
                  .limit(101)
                  .toList();
            });
    // ID 77 is a stale share reference whose current owner no longer matches shared_by_user_id.
    when(directory.activeAgentKeys(any()))
        .thenAnswer(
            inv -> {
              List<AgentSharedProjection.Key> input = inv.getArgument(0);
              assertTrue(input.size() <= 101);
              return input.stream()
                  .filter(k -> k.id() != null && !k.id().equals(uuid(77)))
                  .collect(Collectors.toSet());
            });
    when(agents.sharedProjections(any()))
        .thenAnswer(
            inv -> {
              List<AgentSharedProjection.Key> requested = inv.getArgument(0);
              assertTrue(requested.size() <= 100);
              return requested.stream().map(this::projection).toList();
            });

    TreeSet<UUID> expectedIds = new TreeSet<>(order);
    for (int i = 1; i <= 60; i++) {
      expectedIds.add(uuid(i));
    }
    for (int i = 51; i <= 160; i++) {
      if (i != 77) {
        expectedIds.add(uuid(i));
      }
    }
    List<UUID> expected = expectedIds.stream().toList();

    List<UUID> actual = new ArrayList<>();
    String cursor = null;
    for (int pageNumber = 0; ; pageNumber++) {
      assertTrue(pageNumber < 5, "pagination did not converge");
      List<String> args = cursor == null ? List.of() : List.of("--cursor", cursor);
      var page = JSON.readTree(list.execute(execution, args).getResultJson());
      assertTrue(page.path("items").size() <= 100);
      page.path("items").forEach(n -> actual.add(UUID.fromString(n.path("id").asString())));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
      if (cursor == null) {
        break;
      }
    }
    assertEquals(expected, actual);

    verify(access, never()).canUseAgent(any(), any(), any());
    verify(shares, never()).sharedAgents(any(), any());
  }

  @Test
  void advancesCursorThroughProcessedRawWindowWhenInactiveSharesReducePage() throws Exception {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    List<AgentSharedProjection.Key> sharedAll =
        IntStream.rangeClosed(1, 160)
            .mapToObj(i -> new AgentSharedProjection.Key(OTHER, uuid(i)))
            .toList();
    when(directory.ownedAgentPage(eq(ACTOR), any(), eq(101))).thenReturn(List.of());
    when(shares.sharedAgentPage(eq(ACTOR), eq(SPACE), any(), eq(101)))
        .thenAnswer(
            inv -> {
              UUID after = inv.getArgument(2);
              return sharedAll.stream()
                  .filter(k -> after == null || UuidOrder.compare(k.id(), after) > 0)
                  .limit(101)
                  .toList();
            });
    // Only IDs 1..50 and 102..160 are active; raw page 1 has 50 active rows out of 101 raw rows.
    when(directory.activeAgentKeys(any()))
        .thenAnswer(
            inv -> {
              List<AgentSharedProjection.Key> input = inv.getArgument(0);
              return input.stream()
                  .filter(
                      k ->
                          k.id().getLeastSignificantBits() <= 50
                              || k.id().getLeastSignificantBits() > 101)
                  .collect(Collectors.toSet());
            });
    when(agents.sharedProjections(any()))
        .thenAnswer(
            inv -> {
              List<AgentSharedProjection.Key> keys = inv.getArgument(0);
              return keys.stream().map(this::projection).toList();
            });

    var first = JSON.readTree(list.execute(execution, List.of()).getResultJson());
    assertEquals(50, first.path("items").size());
    assertEquals(SPACE + ":" + uuid(101), first.path("nextCursor").asString());

    var second =
        JSON.readTree(
            list.execute(execution, List.of("--cursor", first.path("nextCursor").asString()))
                .getResultJson());
    assertEquals(59, second.path("items").size());
    assertTrue(second.path("nextCursor").isNull());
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
  void rejectsListBeforeQueryingWhenPlacementIsNotVisible() {
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.empty());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN, list.execute(execution, List.of()).getErrorCode());
    verifyNoInteractions(shares, directory, agents);
  }

  @Test
  void inspectRequiresSameSpaceEligibilityAndReturnsOnlySharedProjection() throws Exception {
    UUID target = UUID.randomUUID();
    UUID owner = UUID.randomUUID();
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    when(access.canUseAgent(ACTOR, target, SPACE)).thenReturn(true);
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
    verify(access, times(1)).canUseAgent(ACTOR, target, SPACE);
    verify(access, times(1)).visiblePlacement(ACTOR, SESSION);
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
