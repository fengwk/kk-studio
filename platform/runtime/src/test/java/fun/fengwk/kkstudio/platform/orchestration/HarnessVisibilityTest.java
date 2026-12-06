package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

class HarnessVisibilityTest {
  private static final UUID ACTOR = id(1);
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(ACTOR, "actor", StudioRole.ADMIN);
  private static final UUID ROOT = id(2);
  private static final UUID SESSION = id(3);
  private static final UUID CHILD = id(4);
  private static final UUID SPACE = id(5);

  private static UUID id(long value) {
    return new UUID(0, value);
  }

  private final ChatSpaceAccess access = mock(ChatSpaceAccess.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final HarnessVisibility visibility = new HarnessVisibility(access, harness);

  @Test
  void childThreadUsesExecutionRootSessionForVisibility() {
    when(harness.threadRoots(List.of(CHILD)))
        .thenReturn(List.of(new ThreadRoot(CHILD, ROOT, SESSION, ThreadKind.USER)));
    Placement placement = new Placement(SPACE, null, null);
    when(access.visiblePlacement(ACTOR, ItemKind.SESSION, SESSION))
        .thenReturn(Optional.of(placement));

    visibility.requireThread(PRINCIPAL, CHILD);

    verify(access).visiblePlacement(ACTOR, ItemKind.SESSION, SESSION);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 200})
  void resolvesDistinctSessionsWithOneAccountCheckAndOnePlacementRead(int count) {
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var relations = mock(ChatSpaceRelations.class);
    var visibility =
        new HarnessVisibility(new ChatSpaceAccess(relations, null, jdbc, null, null), harness);
    when(jdbc.sql(anyString()).param("id", ACTOR).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    var roots =
        IntStream.range(0, count)
            .mapToObj(
                i -> new ThreadRoot(id(1000 + i), id(1000 + i), id(2000 + i), ThreadKind.USER))
            .toList();
    var threads = roots.stream().map(ThreadRoot::threadId).toList();
    var sessions = roots.stream().map(ThreadRoot::sessionId).toList();
    when(harness.threadRoots(threads)).thenReturn(roots);
    Placement placement = new Placement(SPACE, null, null);
    when(relations.visiblePlacements(ACTOR, ItemKind.SESSION, sessions))
        .thenReturn(Map.of(sessions.getFirst(), placement));

    // A full scan page with distinct sessions costs the same as a singleton page.
    clearInvocations(jdbc);
    assertEquals(
        Map.of(
            threads.getFirst(), new HarnessVisibility.VisibleThread(roots.getFirst(), placement)),
        visibility.visibleThreads(PRINCIPAL, threads));
    verify(harness).threadRoots(threads);
    verify(jdbc).sql(anyString());
    verify(relations).visiblePlacements(ACTOR, ItemKind.SESSION, sessions);
    verifyNoMoreInteractions(relations);
  }

  @Test
  void hiddenAndMissingThreadsAreIndistinguishable() {
    when(harness.threadRoots(List.of(CHILD)))
        .thenReturn(List.of(new ThreadRoot(CHILD, ROOT, SESSION, ThreadKind.USER)));
    when(access.visiblePlacement(ACTOR, ItemKind.SESSION, SESSION)).thenReturn(Optional.empty());

    DomainException hidden =
        assertThrows(DomainException.class, () -> visibility.requireThread(PRINCIPAL, CHILD));
    when(harness.threadRoots(List.of(CHILD))).thenReturn(List.of());
    DomainException missing =
        assertThrows(DomainException.class, () -> visibility.requireThread(PRINCIPAL, CHILD));

    assertEquals(DomainErrorCode.NOT_FOUND, hidden.code());
    assertEquals(hidden.reason(), missing.reason());
    assertTrue(visibility.visibleThreads(PRINCIPAL, List.of()).isEmpty());
  }
}
