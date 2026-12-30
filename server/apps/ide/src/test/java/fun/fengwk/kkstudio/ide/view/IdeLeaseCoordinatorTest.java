package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.Snapshot;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.View;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

class IdeLeaseCoordinatorTest {

  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID BROWSER_SESSION =
      UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID EVENT_NODE = UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final UUID CONNECTION = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID CLAIM = UUID.fromString("66666666-6666-4666-8666-666666666666");
  private static final Long USER = 9007199254740993L;
  private static final UUID LOGIN_SESSION = UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final Long CHAT_SPACE = 9007199254740995L;
  private static final String PUBLIC_KEY = "A".repeat(43);
  private static final DaemonConnectionIdentity DAEMON =
      new DaemonConnectionIdentity(ENV, "daemon");

  @Test
  void requiresGrantService() {
    Fixture f = new Fixture();
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeLeaseCoordinator(
                f.views,
                f.transport,
                f.browserUse,
                f.access,
                f.notifications,
                Runnable::run,
                null));
  }

  @Test
  void destroyTerminatesThePeriodicReviewTimer() throws Exception {
    var coordinator = new Fixture().coordinator;
    var field = IdeLeaseCoordinator.class.getDeclaredField("proofReviewTimer");
    field.setAccessible(true);
    var timer = (ScheduledExecutorService) field.get(coordinator);
    coordinator.start();
    coordinator.stop();
    assertTrue(timer.awaitTermination(2, TimeUnit.SECONDS));
  }

  @Test
  void liveBrowserProofRenewsTheExactBindingAndLoginOwner() {
    Fixture fixture = new Fixture();
    IdeBrowserUseAccess.Proof proof =
        new IdeBrowserUseAccess.Proof(ENV, VIEW, BROWSER_SESSION, USER, 7L);
    when(fixture.browserUse.authenticatedBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION))
        .thenReturn(
            Optional.of(
                new IdeBrowserUseAccess.Proofs(USER, PUBLIC_KEY, LOGIN_SESSION, List.of(proof))));

    fixture.coordinator.onEnvironmentReady(ENV);

    verify(fixture.ideDataGrants).issue(DAEMON, USER, LOGIN_SESSION, VIEW, 7L, PUBLIC_KEY);
    verify(fixture.ideDataGrants, never()).markHolderAbsent(DAEMON, VIEW, 7L);
  }

  @Test
  void overlappingReviewsSendOnlyOneRevocationForTheDeniedBinding() {
    Fixture fixture = new Fixture();
    IdeBrowserUseAccess.Proof proof =
        new IdeBrowserUseAccess.Proof(ENV, VIEW, BROWSER_SESSION, USER, 7L);
    when(fixture.browserUse.authenticatedBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION))
        .thenReturn(
            Optional.of(
                new IdeBrowserUseAccess.Proofs(USER, PUBLIC_KEY, LOGIN_SESSION, List.of(proof))));
    when(fixture.access.canUseEnv(USER, ENV.value(), CHAT_SPACE)).thenReturn(false);
    doAnswer(
            invocation -> {
              fixture.coordinator.onEnvironmentReady(ENV);
              return null;
            })
        .doNothing()
        .when(fixture.views)
        .revokeAccess(DAEMON, fixture.view);

    fixture.coordinator.onEnvironmentReady(ENV);

    verify(fixture.views).revokeAccess(DAEMON, fixture.view);
    verify(fixture.ideDataGrants, never()).issue(DAEMON, USER, LOGIN_SESSION, VIEW, 7L, PUBLIC_KEY);
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void failedGrantRevocationIsReportedAndDoesNotSkipTheNextView(CapturedOutput output) {
    Fixture fixture = new Fixture();
    UUID closingViewId = new UUID(0L, 1L);
    View closingView =
        new View(
            closingViewId,
            BROWSER_SESSION,
            EVENT_NODE,
            CONNECTION,
            CLAIM,
            5L,
            "/work",
            "/workspaces/closing.code-workspace",
            IdeViewState.CLOSING,
            true,
            false,
            CHAT_SPACE);
    when(fixture.views.leaseSnapshot(DAEMON))
        .thenReturn(new Snapshot(1L, List.of(closingView, fixture.view)));
    doThrow(DomainException.unavailable("IDE_GRANT_UNAVAILABLE", "grant revoke failed"))
        .when(fixture.ideDataGrants)
        .revokeView(DAEMON, closingViewId, 5L);

    fixture.coordinator.onEnvironmentReady(ENV);

    verify(fixture.ideDataGrants).revokeView(DAEMON, closingViewId, 5L);
    verify(fixture.ideDataGrants).markHolderAbsent(DAEMON, VIEW, 7L);
    assertTrue(
        output
            .getAll()
            .contains(
                "IDE access revocation failed for environment " + ENV + " view " + closingViewId));
    assertTrue(output.getAll().contains("grant revoke failed"));
  }

  @Test
  void environmentLookupFailureDoesNotSkipTheNextReadyEnvironment() {
    Fixture fixture = new Fixture();
    EnvironmentId failingEnv = EnvironmentId.of(1L);
    var failingDaemon = new DaemonConnectionIdentity(failingEnv, "other-daemon");
    when(fixture.transport.readyIdeIdentities()).thenReturn(List.of(failingDaemon, DAEMON));
    when(fixture.transport.connectionIdentity(failingEnv))
        .thenThrow(new IllegalStateException("route lookup failed"));
    fixture.coordinator.start();
    try {
      var resync = ArgumentCaptor.forClass(Runnable.class);
      verify(fixture.notifications).subscribe(eq("chat_space_access"), any(), resync.capture());
      resync.getValue().run();
    } finally {
      fixture.coordinator.stop();
    }

    verify(fixture.ideDataGrants).markHolderAbsent(DAEMON, VIEW, 7L);
  }

  @Test
  void missingLiveProofMarksOnlyThatViewAbsentAndDoesNotRenewIt() {
    Fixture fixture = new Fixture();
    when(fixture.browserUse.authenticatedBoundProofs(EVENT_NODE, CONNECTION, BROWSER_SESSION))
        .thenReturn(Optional.empty());

    fixture.coordinator.onEnvironmentReady(ENV);

    verify(fixture.ideDataGrants).markHolderAbsent(DAEMON, VIEW, 7L);
    verify(fixture.ideDataGrants, never()).issue(DAEMON, USER, LOGIN_SESSION, VIEW, 7L, PUBLIC_KEY);
  }

  @Test
  void anEnvironmentWithoutIdeIsNotAskedForItsViews() {
    Fixture fixture = new Fixture();
    when(fixture.transport.readyIdeIdentities()).thenReturn(List.of());

    fixture.coordinator.onEnvironmentReady(ENV);

    verify(fixture.views, never()).leaseSnapshot(DAEMON);
  }

  private static final class Fixture {
    private final IdeViewService views = mock(IdeViewService.class);
    private final IdeCommandTransport transport = mock(IdeCommandTransport.class);
    private final IdeBrowserUseAccess browserUse = mock(IdeBrowserUseAccess.class);
    private final SpaceAccess access = mock(SpaceAccess.class);
    private final NotificationBus notifications = mock(NotificationBus.class);
    private final IdeDataGrantService ideDataGrants = mock(IdeDataGrantService.class);
    private final View view =
        new View(
            VIEW,
            BROWSER_SESSION,
            EVENT_NODE,
            CONNECTION,
            CLAIM,
            7L,
            "/work",
            "/workspaces/view.code-workspace",
            IdeViewState.OPEN,
            false,
            false,
            CHAT_SPACE);
    private final IdeLeaseCoordinator coordinator;

    private Fixture() {
      when(transport.connectionIdentity(ENV)).thenReturn(Optional.of(DAEMON));
      when(transport.readyIdeIdentities()).thenReturn(List.of(DAEMON));
      when(views.leaseSnapshot(DAEMON)).thenReturn(new Snapshot(1L, List.of(view)));
      when(views.boundUser(DAEMON, VIEW, 7L)).thenReturn(USER);
      when(views.confirmProvenUser(DAEMON, view, USER)).thenReturn(view);
      when(views.isCurrentOpenBinding(DAEMON, view)).thenReturn(true);
      when(access.canUseEnv(USER, ENV.value(), CHAT_SPACE)).thenReturn(true);
      coordinator =
          new IdeLeaseCoordinator(
              views, transport, browserUse, access, notifications, Runnable::run, ideDataGrants);
    }
  }
}
