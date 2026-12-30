package fun.fengwk.kkstudio.studio.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;

import java.util.List;
import java.util.Optional;

class WorkbenchThreadsTest {
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final WorkbenchThreads threads = new WorkbenchThreads(harness, access);

  @Test
  void resolvesOnlyVisiblePublicRoots() {
    when(harness.threadRoots(List.of(1L)))
        .thenReturn(List.of(new ThreadRoot(1L, 2L, 3L, ThreadKind.USER)));
    assertThrows(DomainException.class, () -> threads.resolve(4L, 1L));
    verifyNoInteractions(access);
    when(harness.threadRoots(List.of(2L)))
        .thenReturn(List.of(new ThreadRoot(2L, 2L, 3L, ThreadKind.USER)));
    when(access.visiblePlacement(4L, 3L)).thenReturn(Optional.of(new Placement(5L, 6L, null)));
    assertEquals(new WorkbenchThreads.Location("5", "3"), threads.resolve(4L, 2L));
    assertThrows(DomainException.class, () -> threads.resolve(7L, 2L));
  }
}
