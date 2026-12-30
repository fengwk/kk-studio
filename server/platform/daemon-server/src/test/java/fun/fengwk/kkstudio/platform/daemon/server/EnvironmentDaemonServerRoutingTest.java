package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.CALL_ONE;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.CALL_TWO;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.DAEMON_VERSION;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.capabilityRequest;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.readyEnvelope;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.registration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.FakeControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.RecordingListener;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

class EnvironmentDaemonServerRoutingTest {

  @ParameterizedTest(name = "resync={0}")
  @ValueSource(booleans = {false, true})
  void revocationClosesFencedPendingAndOpenedRoutes(boolean resync) {
    // Both a notification and a resync must check the exact tokens, not just route existence.
    Fixture fixture = new Fixture();
    FakeControlChannel pending = new FakeControlChannel("pending");
    DaemonAdmission.Admitted admission = admitPending(fixture, pending);
    FakeControlChannel opened = connectOtherReady(fixture);
    Consumer<EnvironmentDaemonServer> revoke =
        resync
            ? EnvironmentDaemonServer::resyncInvalidRoutes
            : server -> server.revokeInvalidRoutes(List.of(ENVIRONMENT_ID, OTHER_ENVIRONMENT_ID));

    revoke.accept(fixture.server);
    assertFalse(pending.closed());
    assertFalse(opened.closed());

    var replacementToken = new UUID(0L, 42L);
    fixture.leaseStore.activeLeaseTokens.replace(ENVIRONMENT_ID, replacementToken);
    fixture.leaseStore.activeLeaseTokens.replace(OTHER_ENVIRONMENT_ID, replacementToken);
    revoke.accept(fixture.server);

    assertTrue(pending.closed());
    assertThrows(
        IllegalStateException.class,
        () -> fixture.server.open(admission, pending, pending.ideStream));
    assertTrue(opened.closed());
    assertFalse(fixture.server.connectionIdentity(OTHER_ENVIRONMENT_ID).isPresent());
    assertTrue(fixture.leaseStore.hasActiveLeaseToken(ENVIRONMENT_ID, replacementToken));
    assertTrue(fixture.leaseStore.hasActiveLeaseToken(OTHER_ENVIRONMENT_ID, replacementToken));
  }

  @Test
  void localTurnRequiresCurrentReadyLease() {
    Fixture fixture = new Fixture();
    var store = fixture.leaseStore;
    var first = fixture.openSession("before-ready");
    UUID old = store.activeLeaseTokens.get(ENVIRONMENT_ID);
    assertFalse(store.holdsReadyLease(ENVIRONMENT_ID, old));
    fixture.receive(first, readyEnvelope(1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));
    fixture.sessions.get(first).applyCapabilities(first, Fixture.enabledCapabilities());
    assertTrue(fixture.server.localTurn(ENVIRONMENT_ID.value()).isPresent());
    assertTrue(store.holdsReadyLease(ENVIRONMENT_ID, old));
    assertFalse(store.holdsReadyLease(OTHER_ENVIRONMENT_ID, old));
    store.markLeaseInactive(ENVIRONMENT_ID);
    assertTrue(fixture.server.localTurn(ENVIRONMENT_ID.value()).isEmpty());
    fixture.connectReady("replacement");
    UUID current = store.activeLeaseTokens.get(ENVIRONMENT_ID);
    assertFalse(store.holdsReadyLease(ENVIRONMENT_ID, old));
    assertTrue(store.holdsReadyLease(ENVIRONMENT_ID, current));
    assertTrue(fixture.server.localTurn(ENVIRONMENT_ID.value()).isPresent());
    store.databaseUnavailable = true;
    assertThrows(IllegalStateException.class, () -> store.holdsReadyLease(ENVIRONMENT_ID, current));
  }

  @Test
  void pendingCloseFailureReleasesReplacementLease() {
    Fixture fixture = new Fixture();
    FakeControlChannel old = new FakeControlChannel("old");
    var stale = admitPending(fixture, old);
    fixture.leaseStore.markLeaseInactive(ENVIRONMENT_ID);
    old.closeFailure = new IllegalStateException("close failed");
    var next = new FakeControlChannel("next");
    assertEquals(
        old.closeFailure,
        assertThrows(IllegalStateException.class, () -> admitPending(fixture, next)));
    assertFalse(fixture.leaseStore.activeLeaseTokens.containsKey(ENVIRONMENT_ID));
    assertEquals(1, fixture.leaseStore.releaseCalls);
    assertThrows(IllegalStateException.class, () -> fixture.server.open(stale, old, old.ideStream));
    var retry = admitPending(fixture, next);
    fixture.server.open(retry, next, next.ideStream).close();
  }

  @Test
  void archiveClosesPendingAndOpenedRoutesAndReleasesTheirLeases() {
    // Archiving releases the lease even before a connection has been opened.
    Fixture fixture = new Fixture();
    FakeControlChannel pending = new FakeControlChannel("pending");
    DaemonAdmission.Admitted admission = admitPending(fixture, pending);
    FakeControlChannel opened = connectOtherReady(fixture);

    fixture.server.environmentDeleted(ENVIRONMENT_ID);

    assertTrue(pending.closed());
    assertThrows(
        IllegalStateException.class,
        () -> fixture.server.open(admission, pending, pending.ideStream));
    assertFalse(fixture.leaseStore.activeLeaseTokens.containsKey(ENVIRONMENT_ID));
    assertFalse(opened.closed());

    fixture.server.environmentDeleted(OTHER_ENVIRONMENT_ID);

    assertTrue(opened.closed());
    assertFalse(fixture.server.connectionIdentity(OTHER_ENVIRONMENT_ID).isPresent());
    assertFalse(fixture.leaseStore.activeLeaseTokens.containsKey(OTHER_ENVIRONMENT_ID));
  }

  @Test
  void ideIdentitySnapshotSkipsConnectionsThatAreNotReadyOrHaveNoIde() {
    Fixture fixture = new Fixture();
    FakeControlChannel first = fixture.openSession("first");
    connectOtherReady(fixture);
    var other = new DaemonConnectionIdentity(OTHER_ENVIRONMENT_ID, OTHER_INSTANCE_ID);
    assertEquals(List.of(other), fixture.server.readyIdeIdentities());

    // READY without the ide capability still serves other work, but has no views to review.
    DaemonSession session = fixture.sessions.get(first);
    session.receive(
        readyEnvelope(ENVIRONMENT_ID, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));
    assertTrue(session.applyCapabilities(first, Set.of("file", "exec")));

    assertTrue(fixture.server.connectionIdentity(ENVIRONMENT_ID).isPresent());
    assertEquals(List.of(other), fixture.server.readyIdeIdentities());
  }

  @Test
  void hostPreparationInvokesReadAndAgentContextOnTheMatchingReadyInstance() {
    // Internal host capabilities reach the selected daemon unchanged.
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("host-preparation");
    UUID instance = UUID.fromString(INSTANCE_ID);
    var read = capabilityRequest(CALL_ONE);
    var agentContext =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.AGENT_CONTEXT),
            new EnvironmentCapabilityCall(
                CALL_TWO.toString(),
                "{\"cwd\":\"/srv/repo\",\"skillIds\":[],\"useProjectSkills\":false,"
                    + "\"builtinAgentsMdPaths\":[]}"),
            Duration.ofSeconds(5));
    var hostWorkspace =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.HOST_WORKSPACE),
            new EnvironmentCapabilityCall(UUID.randomUUID().toString(), "{\"op\":\"AVAILABLE\"}"),
            Duration.ofSeconds(5));

    for (var request : List.of(read, agentContext, hostWorkspace)) {
      fixture.server.invokeOnReadyInstance(
          ENVIRONMENT_ID, instance, request, new RecordingListener());

      var envelope = channel.lastEnvelope();
      assertEquals(MessageType.INVOKE, envelope.getMessageType());
      assertEquals(request.call().id(), envelope.getInvocationId());
      assertEquals(request.descriptor().id().value(), envelope.getInvoke().getCapabilityId());
    }
  }

  @Test
  void hostPreparationRejectsOtherCapabilitiesAndOtherInstancesWithoutSending() {
    // A healthy route is not a fallback for unsupported queries or a stale instance selection.
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("host-preparation-rejection");
    var grep =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_GREP),
            new EnvironmentCapabilityCall(
                CALL_ONE.toString(), "{\"pattern\":\"value\",\"path\":\"/srv/repo\"}"),
            Duration.ofSeconds(5));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            fixture.server.invokeOnReadyInstance(
                ENVIRONMENT_ID, UUID.fromString(INSTANCE_ID), grep, new RecordingListener()));
    assertThrows(
        EnvironmentDaemonInstanceMismatchException.class,
        () ->
            fixture.server.invokeOnReadyInstance(
                ENVIRONMENT_ID,
                UUID.fromString(OTHER_INSTANCE_ID),
                capabilityRequest(CALL_TWO),
                new RecordingListener()));
    assertEquals(0, channel.countOf(MessageType.INVOKE));
    assertFalse(channel.closed());
  }

  private static DaemonAdmission.Admitted admitPending(
      Fixture fixture, FakeControlChannel channel) {
    return assertInstanceOf(
        DaemonAdmission.Admitted.class,
        fixture.server.admit(registration(ENVIRONMENT_ID, TOKEN, INSTANCE_ID), channel::close));
  }

  private static FakeControlChannel connectOtherReady(Fixture fixture) {
    return fixture.connectReady(
        OTHER_ENVIRONMENT_ID, "other-ready", OTHER_INSTANCE_ID, OTHER_TOKEN);
  }
}
