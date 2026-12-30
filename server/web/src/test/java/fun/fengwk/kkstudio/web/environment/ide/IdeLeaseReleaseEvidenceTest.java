package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.daemon.IdeCall;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.Snapshot;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.View;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewSummary;
import fun.fengwk.kkstudio.web.environment.ide.IdeLeaseExpiryAcceptanceTest.OpenedView;

import java.util.List;
import java.util.UUID;

class IdeLeaseReleaseEvidenceTest {

  private final DaemonConnectionIdentity owner =
      new DaemonConnectionIdentity(EnvironmentId.of(1L), UUID.randomUUID().toString());
  private final OpenedView opened = new OpenedView(owner, UUID.randomUUID(), 2);
  private final IdeResult empty = IdeResult.newBuilder().setOk(true).setRevision(4).build();

  @Test
  void waitsForTheOwnersPeriodicReviewBeforeCheckingBrowserRejection() {
    assertFalse(opened.ownerObservedClose(new Snapshot(opened.revision(), List.of())));
    assertFalse(opened.ownerObservedClose(snapshot(3, IdeViewState.OPEN)));
    assertTrue(opened.ownerObservedClose(snapshot(3, IdeViewState.CLOSING)));
    assertTrue(opened.ownerObservedClose(new Snapshot(4, List.of())));
  }

  private Snapshot snapshot(long revision, IdeViewState state) {
    var view =
        new View(
            opened.viewId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            null,
            "/workspace/lease.code-workspace",
            state,
            false,
            false,
            1L);
    return new Snapshot(revision, List.of(view));
  }

  @Test
  void waitsForDeletionEvenWhenClosingHasStarted() {
    var closing =
        IdeViewSummary.newBuilder()
            .setViewId(opened.viewId().toString())
            .setBrowserSessionId(UUID.randomUUID().toString())
            .setEventNodeId(UUID.randomUUID().toString())
            .setConnectionId(UUID.randomUUID().toString())
            .setClaimId(UUID.randomUUID().toString())
            .setBindingEpoch(1L)
            .setWorkspacePath("/workspace/lease.code-workspace")
            .setState(IdeViewState.CLOSING);
    var listed = empty.toBuilder().setRevision(3).addViews(closing).build();
    assertFalse(opened.releasedBy(new IdeCall(listed, owner), owner));
    assertTrue(opened.releasedBy(new IdeCall(empty, owner), owner));
  }

  @Test
  void rejectsEmptyListsFromAnotherGenerationOrAfterHandoff() {
    var replacement =
        new DaemonConnectionIdentity(owner.environmentId(), UUID.randomUUID().toString());
    assertThrows(
        AssertionError.class, () -> opened.releasedBy(new IdeCall(empty, replacement), owner));
    assertThrows(
        AssertionError.class, () -> opened.releasedBy(new IdeCall(empty, owner), replacement));
  }

  @Test
  void rejectsFailedIncompleteAndStaleEvidence() {
    reject(empty.toBuilder().setOk(false).setCode("UNAVAILABLE").setMessage("failed").build());
    reject(empty.toBuilder().setViewId(opened.viewId().toString()).build());
    reject(empty.toBuilder().clearRevision().build());
    reject(empty.toBuilder().setRevision(opened.revision()).build());
  }

  private void reject(IdeResult reply) {
    assertThrows(AssertionError.class, () -> opened.releasedBy(new IdeCall(reply, owner), owner));
  }
}
