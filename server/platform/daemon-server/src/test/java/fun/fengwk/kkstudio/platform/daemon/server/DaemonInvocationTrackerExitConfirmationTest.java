package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.completedEnvelope;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.executionExitedEnvelope;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.SerialListener;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Exit-confirmation claims are bound to one listener registration. */
class DaemonInvocationTrackerExitConfirmationTest {

  @Test
  void attachCannotReplaceClaimedTombstoneAndCanAttachAfterClaimRelease() {
    DaemonInvocationTracker tracker = new DaemonInvocationTracker();
    String invocationId = "9007199254740993";
    ActiveInvocation original = active(invocationId, INSTANCE_ID);
    tracker.register(original);
    assertTrue(tracker.retire(original));
    ExitConfirmation claimed =
        tracker.claimExitConfirmation(ENVIRONMENT_ID, invocationId, INSTANCE_ID).orElseThrow();

    ActiveInvocation attached = active(invocationId, INSTANCE_ID);
    assertThrows(IllegalArgumentException.class, () -> tracker.registerAttach(attached));
    assertTrue(tracker.completeExitConfirmation(ENVIRONMENT_ID, invocationId, claimed, false));

    tracker.registerAttach(attached);
    assertSame(attached, tracker.registeredInvocation(ENVIRONMENT_ID, invocationId));
  }

  @Test
  void onlyFreshShellClaimOnSameDaemonCanReplaceReleasedRegistration() {
    var tracker = new DaemonInvocationTracker();
    String id = "9102";
    var original = new ClaimListener(1);
    var old = active(id, INSTANCE_ID, "process.exec", original);
    tracker.register(old);
    var next = new ClaimListener(2);
    var replacement = active(id, INSTANCE_ID, "process.exec", next);
    assertThrows(
        EnvironmentCapabilityUnavailableException.class, () -> tracker.registerAttach(replacement));
    var proof = tracker.claimExitConfirmation(ENVIRONMENT_ID, id, INSTANCE_ID).orElseThrow();
    original.released = true;
    assertThrows(
        IllegalArgumentException.class, () -> tracker.registerAttach(active(id, INSTANCE_ID)));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () ->
            tracker.registerAttach(active(id, INSTANCE_ID, "process.exec", new ClaimListener(1))));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () -> tracker.registerAttach(active(id, OTHER_INSTANCE_ID, "process.exec", next)));
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () -> tracker.registerAttach(active(id, INSTANCE_ID, "fs.read", next)));
    assertThrows(IllegalArgumentException.class, () -> tracker.register(replacement));

    tracker.registerAttach(replacement);
    assertFalse(tracker.retire(old));
    assertFalse(tracker.unregister(old));
    assertFalse(tracker.completeExitConfirmation(ENVIRONMENT_ID, id, proof, true));
    assertSame(
        next,
        tracker.claimExitConfirmation(ENVIRONMENT_ID, id, INSTANCE_ID).orElseThrow().listener);
  }

  @Test
  void shellReattachRetainsReplayUntilResultAndDoesNotCloseOnBusy() {
    var fixture = new Fixture();
    var channel = fixture.connectReady("shell-reattach");
    Long id = 9102L;
    var old = new ClaimListener(1);
    fixture.server.attach(ENVIRONMENT_ID, id, "process.exec", old);
    old.released = true;
    fixture.receive(channel, completedEnvelope(id.toString(), "result"));
    fixture.receive(channel, executionExitedEnvelope(id.toString()));
    assertEquals(0, channel.countOf(MessageType.EXECUTION_EXIT_ACK));
    assertEquals(List.of("complete:result"), old.events());

    var busy = new ClaimListener(2);
    channel.busyNextOffer = true;
    assertThrows(
        EnvironmentCapabilityUnavailableException.class,
        () -> fixture.server.attach(ENVIRONMENT_ID, id, "process.exec", busy));
    assertFalse(channel.closed());
    busy.released = true;
    var next = new ClaimListener(3);
    fixture.server.attach(ENVIRONMENT_ID, id, "process.exec", next);
    fixture.receive(channel, completedEnvelope(id.toString(), "result"));
    next.durableResult = true;
    fixture.receive(channel, executionExitedEnvelope(id.toString()));
    assertEquals(List.of("complete:result", "exit"), next.events());
    assertEquals(1, channel.countOf(MessageType.EXECUTION_EXIT_ACK));
    assertEquals(0, channel.countOf(MessageType.CANCEL));
    assertEquals(0, channel.countOf(MessageType.INVOKE));
  }

  @Test
  void claimedTombstonesCannotPreventTheTrackerCapacityBound() {
    DaemonInvocationTracker tracker = new DaemonInvocationTracker();
    List<String> invocationIds = new ArrayList<>();
    List<ExitConfirmation> claims = new ArrayList<>();
    for (int index = 0; index <= DaemonInvocationTracker.MAX_INVOCATION_TOMBSTONES; index++) {
      String invocationId = Long.toString(index + 1L);
      ActiveInvocation active = active(invocationId, INSTANCE_ID);
      tracker.register(active);
      ExitConfirmation claim =
          tracker.claimExitConfirmation(ENVIRONMENT_ID, invocationId, INSTANCE_ID).orElseThrow();
      assertTrue(tracker.retire(active));
      invocationIds.add(invocationId);
      claims.add(claim);
    }

    long retained =
        invocationIds.stream().filter(id -> tracker.hasTombstone(ENVIRONMENT_ID, id)).count();
    assertEquals(DaemonInvocationTracker.MAX_INVOCATION_TOMBSTONES, retained);
    assertFalse(
        tracker.completeExitConfirmation(
            ENVIRONMENT_ID, invocationIds.getFirst(), claims.getFirst(), false),
        "an evicted claim cannot later deliver or acknowledge an exit fact");
    assertTrue(
        tracker.completeExitConfirmation(
            ENVIRONMENT_ID, invocationIds.getLast(), claims.getLast(), false));
  }

  private static ActiveInvocation active(String invocationId, String daemonInstanceId) {
    return active(invocationId, daemonInstanceId, "process.exec", new SerialListener());
  }

  private static ActiveInvocation active(
      String invocationId, String daemonInstanceId, String capability, SerialListener listener) {
    return new ActiveInvocation(
        ENVIRONMENT_ID,
        invocationId,
        capability,
        listener,
        Duration.ZERO,
        daemonInstanceId,
        ignored -> {},
        () -> null);
  }

  private static final class ClaimListener extends SerialListener
      implements EnvironmentCapabilityClaimListener {
    private final UUID claimToken;
    boolean released;
    boolean durableResult;

    ClaimListener(long token) {
      claimToken = new UUID(0, token);
    }

    @Override
    public UUID claimToken() {
      return claimToken;
    }

    @Override
    public boolean claimReleased() {
      return released;
    }

    @Override
    public boolean readyToConfirmExit() {
      return durableResult;
    }
  }
}
