package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.List;
import java.util.Optional;

class SpaceBranchRenameTest {
  private final SpaceService spaces = mock(SpaceService.class);
  private final HarnessRuntime harness = mock(HarnessRuntime.class);
  private final HarnessPlacementQuery queries = mock(HarnessPlacementQuery.class);
  private final SpaceRelations placements = mock(SpaceRelations.class);
  private final SpaceSessions sessions =
      new SpaceSessions(spaces, mock(JdbcClient.class), harness, queries, placements);
  private final SpaceDirectory.Rename command = new SpaceDirectory.Rename(3L, "new", "old");

  @Test
  void refusesInternalOrOutOfSpaceTargets() {
    when(queries.threadRoots(List.of(3L)))
        .thenReturn(List.of(new HarnessPlacementQuery.ThreadRoot(3L, 5L, 4L, ThreadKind.SUBAGENT)))
        .thenReturn(List.of(new HarnessPlacementQuery.ThreadRoot(3L, 3L, 4L, ThreadKind.USER)));
    assertThrows(DomainException.class, () -> sessions.renameBranch(1L, 2L, command));
    verifyNoInteractions(placements);
    assertThrows(DomainException.class, () -> sessions.renameBranch(1L, 2L, command));
    verify(placements).lockPlacement(2L, 4L);
    verifyNoInteractions(harness);
  }

  @Test
  void signalsDirectoryOnlyOnChange() {
    when(queries.threadRoots(List.of(3L)))
        .thenReturn(List.of(new HarnessPlacementQuery.ThreadRoot(3L, 3L, 4L, ThreadKind.USER)));
    when(placements.lockPlacement(2L, 4L))
        .thenReturn(Optional.of(new SpaceRelations.Placement(2L, 5L, null)));
    when(harness.renameBranch(4L, 3L, "new", "old")).thenReturn(true);
    sessions.renameBranch(1L, 2L, command);
    verify(spaces).lockMember(1L, 2L);
    sessions.renameBranch(1L, 2L, new SpaceDirectory.Rename(3L, "new", "new"));
    verify(spaces).directoryChanged(2L);
  }
}
