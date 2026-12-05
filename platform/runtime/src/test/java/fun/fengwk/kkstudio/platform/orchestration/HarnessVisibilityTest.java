package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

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
import java.util.Optional;
import java.util.UUID;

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
