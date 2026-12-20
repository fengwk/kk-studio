package fun.fengwk.kkstudio.platform.orchestration.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.getField;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

class RelayTargetAdmissionTest {
  @Test
  void admitsAUserOnlyWhenTheTargetRegistryHasItsConnectionGrant() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID ownerId = UUID.randomUUID();
    Daemon target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    byte[] subjectKey = new byte[32];
    GrantKey key = GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(subjectKey)).build();
    Grant grant = Grant.newBuilder().setKey(key).build();
    var entry =
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(environmentId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(userId, UUID.randomUUID(), UUID.randomUUID()),
            grant);
    var registry = mock(DaemonGrantRegistry.class);
    var revocation = new AtomicReference<Consumer<DaemonGrantRegistry.Entry>>();
    doAnswer(
            invocation -> {
              revocation.set(invocation.getArgument(0));
              return null;
            })
        .when(registry)
        .addRevocationListener(any());
    when(registry.find(any(), any(), any()))
        .thenAnswer(
            invocation ->
                ((Predicate<DaemonGrantRegistry.Entry>) invocation.getArgument(2)).test(entry)
                    ? Optional.of(entry)
                    : Optional.empty());
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var environments = mock(EnvironmentRepository.class);
    Environment environment = new Environment();
    environment.setOwnerUserId(ownerId);
    when(environments.getById(environmentId)).thenReturn(environment);
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var connections = mock(RelayConnections.class);
    var stream = mock(MuxStream.class);
    when(stream.awaitAcknowledgment()).thenReturn(new byte[0]);
    when(connections.openRelay(target)).thenReturn(stream);

    RelayTarget relayTarget =
        new RelayTarget(
            connections, grants, mock(TempRelayAuthorization.class), provider, environments);
    var result =
        relayTarget.openAcknowledged(
            new RelayTarget.RelayAdmission(environmentId, instanceId, userId, null, null));

    assertNull(result.failure());
    assertNotNull(result.stream());
    verify(connections).openRelay(target);
    assertNotNull(revocation.get());
    doReturn(Optional.empty()).when(registry).find(any(), any(), any());
    revocation.get().accept(entry);
    verify(stream, timeout(5000)).close();
    result.close();
  }

  @Test
  void refusesUnregisteredUsersButAllowsRelayToAndFromRelayOnlyEnvironments() throws Exception {
    UUID targetId = UUID.randomUUID();
    UUID sourceId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    Daemon target =
        new Daemon(
            targetId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var registry = mock(DaemonGrantRegistry.class);
    var entry =
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(targetId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(actor, UUID.randomUUID(), UUID.randomUUID()),
            Grant.newBuilder()
                .setKey(
                    GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])).build())
                .build());
    when(registry.find(any(), any(), any()))
        .thenAnswer(
            invocation ->
                ((Predicate<DaemonGrantRegistry.Entry>) invocation.getArgument(2)).test(entry)
                    ? Optional.of(entry)
                    : Optional.empty());
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var environments = mock(EnvironmentRepository.class);
    Environment targetEnvironment = new Environment();
    targetEnvironment.setOwnerUserId(actor);
    targetEnvironment.setRelayOnly(true);
    when(environments.getById(targetId)).thenReturn(targetEnvironment);
    Environment sourceEnvironment = new Environment();
    sourceEnvironment.setOwnerUserId(UUID.randomUUID());
    sourceEnvironment.setRelayOnly(true);
    when(environments.getById(sourceId)).thenReturn(sourceEnvironment);
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(targetId)).thenReturn(target);
    var connections = mock(RelayConnections.class);
    var stream = mock(MuxStream.class);
    when(stream.awaitAcknowledgment()).thenReturn(new byte[0]);
    when(connections.openRelay(target)).thenReturn(stream);
    var targetService =
        new RelayTarget(
            connections, grants, mock(TempRelayAuthorization.class), provider, environments);

    var unknownUser =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(targetId, instanceId, UUID.randomUUID(), null, null));
    byte[] wrongKey = new byte[32];
    wrongKey[0] = 1;
    var unregisteredBrowserKey =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(
                targetId, instanceId, actor, null, RelayTypes.encodePublicKey(wrongKey)));
    var wrongRegisteredBrowserUser =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(
                targetId,
                instanceId,
                UUID.randomUUID(),
                null,
                RelayTypes.encodePublicKey(new byte[32])));
    var nonOwnerDaemon =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(
                targetId, instanceId, null, sourceId, RelayTypes.encodePublicKey(new byte[32])));

    assertEquals(RelayTarget.AdmissionFailure.UNAUTHORIZED, unknownUser.failure());
    assertEquals(RelayTarget.AdmissionFailure.UNAUTHORIZED, unregisteredBrowserKey.failure());
    assertEquals(RelayTarget.AdmissionFailure.UNAUTHORIZED, wrongRegisteredBrowserUser.failure());
    assertNull(nonOwnerDaemon.failure());
    verify(connections).openRelay(target);
    when(connections.openRelay(target)).thenReturn(null);
    var unavailableStream =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(targetId, instanceId, actor, null, null));
    assertEquals(RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE, unavailableStream.failure());
  }

  @Test
  void registryAdmissionRequiresAnAvailableOwnerAndGrantActor() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    byte[] subjectKey = new byte[32];
    String encodedKey = RelayTypes.encodePublicKey(subjectKey);
    Daemon target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var registry = mock(DaemonGrantRegistry.class);
    var entry =
        new AtomicReference<>(
            new DaemonGrantRegistry.Entry(
                new EnvironmentId(environmentId),
                instanceId.toString(),
                new DaemonGrantRegistry.Owner(actor, UUID.randomUUID(), UUID.randomUUID()),
                Grant.newBuilder()
                    .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(subjectKey)))
                    .build()));
    when(registry.find(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              var current = entry.get();
              return ((Predicate<DaemonGrantRegistry.Entry>) invocation.getArgument(2))
                      .test(current)
                  ? Optional.of(current)
                  : Optional.empty();
            });
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var environments = mock(EnvironmentRepository.class);
    Environment targetEnvironment = new Environment();
    targetEnvironment.setOwnerUserId(actor);
    when(environments.getById(environmentId)).thenReturn(targetEnvironment);
    var relayTarget =
        new RelayTarget(
            mock(RelayConnections.class),
            grants,
            mock(TempRelayAuthorization.class),
            provider,
            environments);
    var request =
        new RelayTarget.RelayAdmission(environmentId, instanceId, null, environmentId, encodedKey);

    var missingOwnerRegistry =
        new RelayTarget(
            mock(RelayConnections.class), grants, mock(TempRelayAuthorization.class), null, null);
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED,
        missingOwnerRegistry.openAcknowledged(request).failure());

    when(grants.readyDaemon(environmentId)).thenReturn(null);
    assertEquals(
        RelayTarget.AdmissionFailure.TARGET_UNAVAILABLE,
        relayTarget.openAcknowledged(request).failure());
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    when(environments.getById(environmentId)).thenReturn(null);
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED, relayTarget.openAcknowledged(request).failure());
    when(environments.getById(environmentId)).thenReturn(targetEnvironment);
    when(provider.getIfAvailable()).thenReturn(null);
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED, relayTarget.openAcknowledged(request).failure());
    when(provider.getIfAvailable()).thenReturn(server);
    assertNull(
        relayTarget
            .authorizeRelay(
                new RelayTarget.RelayAdmission(environmentId, instanceId, actor, null, encodedKey))
            .failure());
    entry.set(
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(environmentId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(null, UUID.randomUUID(), UUID.randomUUID()),
            entry.get().grant()));
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED, relayTarget.openAcknowledged(request).failure());
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED,
        relayTarget
            .openAcknowledged(
                new RelayTarget.RelayAdmission(
                    environmentId, instanceId, UUID.randomUUID(), null, encodedKey))
            .failure());
    entry.set(
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(environmentId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(actor, UUID.randomUUID(), UUID.randomUUID()),
            Grant.newBuilder()
                .setKey(
                    GrantKey.newBuilder()
                        .setSubjectKey(ByteString.copyFrom(subjectKey))
                        .setStreamType("file")
                        .setReference(UUID.randomUUID().toString()))
                .build()));
    assertEquals(
        RelayTarget.AdmissionFailure.UNAUTHORIZED, relayTarget.openAcknowledged(request).failure());
  }

  @Test
  void closesStreamIfGrantIsRevokedDuringTargetOpen() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    Daemon target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    Grant connectionGrant =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])))
            .build();
    var entry =
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(environmentId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(actor, UUID.randomUUID(), UUID.randomUUID()),
            connectionGrant);
    var registry = mock(DaemonGrantRegistry.class);
    var lookupCount = new AtomicInteger();
    when(registry.find(any(), any(), any()))
        .thenAnswer(
            invocation ->
                lookupCount.getAndIncrement() == 0 ? Optional.of(entry) : Optional.empty());
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var environments = mock(EnvironmentRepository.class);
    when(environments.getById(environmentId)).thenReturn(new Environment());
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var connections = mock(RelayConnections.class);
    var stream = mock(MuxStream.class);
    when(connections.openRelay(target)).thenReturn(stream);
    RelayTarget relayTarget =
        new RelayTarget(
            connections, grants, mock(TempRelayAuthorization.class), provider, environments);

    var result =
        relayTarget.openAcknowledged(
            new RelayTarget.RelayAdmission(environmentId, instanceId, actor, null, null));

    assertEquals(RelayTarget.AdmissionFailure.UNAUTHORIZED, result.failure());
    verify(stream).close();
  }

  @Test
  void relayOnlyTargetAllowsARegisteredGrantActor() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    Daemon target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var registry = mock(DaemonGrantRegistry.class);
    var entry =
        new DaemonGrantRegistry.Entry(
            new EnvironmentId(environmentId),
            instanceId.toString(),
            new DaemonGrantRegistry.Owner(actor, UUID.randomUUID(), UUID.randomUUID()),
            Grant.newBuilder()
                .setKey(
                    GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])).build())
                .build());
    when(registry.find(any(), any(), any()))
        .thenAnswer(
            invocation ->
                ((Predicate<DaemonGrantRegistry.Entry>) invocation.getArgument(2)).test(entry)
                    ? Optional.of(entry)
                    : Optional.empty());
    var revocation = new AtomicReference<Consumer<DaemonGrantRegistry.Entry>>();
    doAnswer(
            invocation -> {
              revocation.set(invocation.getArgument(0));
              return null;
            })
        .when(registry)
        .addRevocationListener(any());
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var environments = mock(EnvironmentRepository.class);
    Environment targetEnvironment = new Environment();
    targetEnvironment.setOwnerUserId(UUID.randomUUID());
    targetEnvironment.setRelayOnly(true);
    when(environments.getById(environmentId)).thenReturn(targetEnvironment);
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId)).thenReturn(target);
    var connections = mock(RelayConnections.class);
    var stream = mock(MuxStream.class);
    when(stream.awaitAcknowledgment()).thenReturn(new byte[0]);
    when(connections.openRelay(target)).thenReturn(stream);
    var targetService =
        new RelayTarget(
            connections, grants, mock(TempRelayAuthorization.class), provider, environments);

    var result =
        targetService.openAcknowledged(
            new RelayTarget.RelayAdmission(
                environmentId,
                instanceId,
                null,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));

    assertNull(result.failure());
    verify(connections).openRelay(target);
    assertNotNull(revocation.get());
    byte[] wrongSubjectKey = new byte[32];
    wrongSubjectKey[0] = 1;
    Grant wrongKey =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(wrongSubjectKey)))
            .build();
    revocation
        .get()
        .accept(
            new DaemonGrantRegistry.Entry(
                new EnvironmentId(UUID.randomUUID()),
                instanceId.toString(),
                entry.owner(),
                wrongKey));
    verify(stream, never()).close();
    doReturn(Optional.empty()).when(registry).find(any(), any(), any());
    revocation.get().accept(entry);
    verify(stream, timeout(5000)).close();
  }

  @Test
  void registersPublicationsOnlyForCurrentDaemonsAndMapsRegistrationFailuresToDeclines() {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    UUID entryId = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
    Daemon daemon =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    var grants = mock(RelayGrants.class);
    when(grants.isCurrent(daemon)).thenReturn(true);
    var temp = mock(TempRelayAuthorization.class);
    when(temp.register(eq(daemon), any(TempRelayAuthorization.Publication.class)))
        .thenReturn(receiptId);
    RelayTarget relayTarget =
        new RelayTarget(mock(RelayConnections.class), grants, temp, null, null);
    TempPublication report = publication(operationId, entryId);

    assertEquals(receiptId, relayTarget.register(daemon, report));

    when(grants.isCurrent(daemon)).thenReturn(false);
    assertNull(relayTarget.register(daemon, report));
    when(grants.isCurrent(daemon)).thenReturn(true);
    when(temp.register(eq(daemon), any(TempRelayAuthorization.Publication.class)))
        .thenThrow(DomainException.forbidden("TEMP_RELAY_DENIED", "authorization revoked"));
    assertNull(relayTarget.register(daemon, report));
    when(temp.register(eq(daemon), any(TempRelayAuthorization.Publication.class)))
        .thenThrow(new IllegalStateException("storage unavailable"));
    assertNull(relayTarget.register(daemon, report));
    TempPublication malformed = report.toBuilder().setOperationId("not-a-uuid").build();
    assertNull(relayTarget.register(daemon, malformed));
  }

  @Test
  void streamGrantRevocationRetainsRelayUntilItsConnectionGrantIsRevoked() throws Exception {
    UUID userId = UUID.randomUUID();
    var fixture = new RevocationFixture(userId);
    byte[] subjectKey = new byte[32];
    var connectionGrant = fixture.entry(subjectKey, "");
    var streamGrant = fixture.entry(subjectKey, "file");
    var otherHolderStream = fixture.entry(subjectKey, "file");
    fixture.grants.add(connectionGrant);
    fixture.grants.add(streamGrant);
    fixture.grants.add(otherHolderStream);
    var result = fixture.openByKey(subjectKey);
    assertNull(result.failure());

    fixture.grants.remove(streamGrant);
    fixture.revoke(streamGrant);
    fixture.awaitRegistryRecheck();
    verify(fixture.stream, never()).close();

    fixture.grants.remove(otherHolderStream);
    fixture.grants.remove(connectionGrant);
    fixture.revoke(connectionGrant);
    assertTrue(fixture.closed.await(5, TimeUnit.SECONDS));
    verify(fixture.stream).close();
  }

  @Test
  void revokingOneOfUsersBrowserConnectionGrantsRetainsAuthorizedRelay() throws Exception {
    UUID userId = UUID.randomUUID();
    var fixture = new RevocationFixture(userId);
    byte[] firstKey = new byte[32];
    byte[] secondKey = new byte[32];
    secondKey[0] = 1;
    var firstGrant = fixture.entry(firstKey, "");
    var secondGrant = fixture.entry(secondKey, "");
    fixture.grants.add(firstGrant);
    fixture.grants.add(secondGrant);
    var result = fixture.open(userId);
    assertNull(result.failure());

    fixture.grants.remove(firstGrant);
    fixture.revoke(firstGrant);
    fixture.awaitRegistryRecheck();
    verify(fixture.stream, never()).close();

    fixture.grants.remove(secondGrant);
    fixture.revoke(secondGrant);
    assertTrue(fixture.closed.await(5, TimeUnit.SECONDS));
    verify(fixture.stream).close();
  }

  private static TempPublication publication(UUID operationId, UUID entryId) {
    return TempPublication.newBuilder()
        .setOperationId(operationId.toString())
        .setManagedEntryId(entryId.toString())
        .setFilename("file.txt")
        .setMediaType("text/plain")
        .setSizeBytes(1)
        .setSha256("0".repeat(64))
        .setRelativePath("file.txt")
        .setExpiresAtMs(Instant.now().plusSeconds(60).toEpochMilli())
        .build();
  }

  @Test
  @Timeout(3)
  void closesAndUnregistersRelayWhenAckDoesNotArrive() throws Exception {
    // Keep the ACK pending until cancellation or close so only the configured bound can expire.
    var fixture = new RevocationFixture(UUID.randomUUID());
    fixture.grants.add(fixture.entry(new byte[32], ""));
    when(fixture.stream.awaitAcknowledgment())
        .thenAnswer(
            invocation -> {
              fixture.closed.await();
              return new byte[0];
            });

    var failure =
        assertThrows(
            IOException.class,
            () ->
                fixture.relayTarget.openAcknowledged(
                    fixture.userAdmission(), Duration.ofMillis(50)));

    assertInstanceOf(TimeoutException.class, failure.getCause());
    fixture.assertReleased();
  }

  @Test
  void closesAndUnregistersRelayWhenAckFails() throws Exception {
    // A failed target ACK must propagate unchanged without leaving an active relay.
    var fixture = new RevocationFixture(UUID.randomUUID());
    fixture.grants.add(fixture.entry(new byte[32], ""));
    var failure = new IOException("ACK failed");
    when(fixture.stream.awaitAcknowledgment()).thenThrow(failure);

    assertSame(failure, assertThrows(IOException.class, () -> fixture.open(fixture.userId)));
    fixture.assertReleased();
  }

  @Test
  void closesAndUnregistersRelayWhenSecondAuthorizationThrows() throws Exception {
    // Fail authorization only after target OPEN and before the ACK wait starts.
    var fixture = new RevocationFixture(UUID.randomUUID());
    var failure = new IllegalStateException("Target registry unavailable");
    doReturn(Optional.of(fixture.entry(new byte[32], "")))
        .doThrow(failure)
        .when(fixture.registry)
        .find(any(), any(), any());

    assertSame(
        failure, assertThrows(IllegalStateException.class, () -> fixture.open(fixture.userId)));
    verify(fixture.stream, never()).awaitAcknowledgment();
    fixture.assertReleased();
  }

  private static final class RevocationFixture {
    private final UUID environmentId = UUID.randomUUID();
    private final UUID instanceId = UUID.randomUUID();
    private final UUID userId;
    private final Daemon target =
        new Daemon(
            environmentId, instanceId, UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    private final CopyOnWriteArrayList<DaemonGrantRegistry.Entry> grants =
        new CopyOnWriteArrayList<>();
    private final AtomicReference<Consumer<DaemonGrantRegistry.Entry>> revocation =
        new AtomicReference<>();
    private final AtomicReference<CountDownLatch> recheck = new AtomicReference<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    private final MuxStream stream = mock(MuxStream.class);
    private final RelayTarget relayTarget;

    private RevocationFixture(UUID userId) throws Exception {
      this.userId = userId;
      doAnswer(
              invocation -> {
                revocation.set(invocation.getArgument(0));
                return null;
              })
          .when(registry)
          .addRevocationListener(any());
      when(registry.find(any(), any(), any()))
          .thenAnswer(
              invocation -> {
                Predicate<DaemonGrantRegistry.Entry> predicate = invocation.getArgument(2);
                Optional<DaemonGrantRegistry.Entry> matching =
                    grants.stream().filter(predicate).findFirst();
                CountDownLatch latch = recheck.get();
                if (latch != null) {
                  latch.countDown();
                }
                return matching;
              });
      var server = mock(EnvironmentDaemonServer.class);
      when(server.grantRegistry()).thenReturn(registry);
      @SuppressWarnings("unchecked")
      ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
      when(provider.getIfAvailable()).thenReturn(server);
      var environments = mock(EnvironmentRepository.class);
      when(environments.getById(environmentId)).thenReturn(new Environment());
      var relayGrants = mock(RelayGrants.class);
      when(relayGrants.readyDaemon(environmentId)).thenReturn(target);
      var connections = mock(RelayConnections.class);
      when(stream.awaitAcknowledgment()).thenReturn(new byte[0]);
      when(connections.openRelay(target)).thenReturn(stream);
      doAnswer(
              invocation -> {
                closed.countDown();
                return null;
              })
          .when(stream)
          .close();
      relayTarget =
          new RelayTarget(
              connections, relayGrants, mock(TempRelayAuthorization.class), provider, environments);
    }

    private DaemonGrantRegistry.Entry entry(byte[] subjectKey, String streamType) {
      GrantKey.Builder key =
          GrantKey.newBuilder()
              .setSubjectKey(ByteString.copyFrom(subjectKey))
              .setStreamType(streamType);
      if (!streamType.isEmpty()) {
        key.setReference(UUID.randomUUID().toString());
      }
      return new DaemonGrantRegistry.Entry(
          new EnvironmentId(environmentId),
          instanceId.toString(),
          new DaemonGrantRegistry.Owner(userId, UUID.randomUUID(), UUID.randomUUID()),
          Grant.newBuilder().setKey(key).build());
    }

    private void assertReleased() throws IOException {
      verify(stream).close();
      assertTrue(((Map<?, ?>) getField(relayTarget, "activeRelays")).isEmpty());
    }

    private RelayTarget.RelayAdmission userAdmission() {
      return new RelayTarget.RelayAdmission(environmentId, instanceId, userId, null, null);
    }

    private RelayTarget.AdmissionResult open(UUID sourceUserId) throws Exception {
      return relayTarget.openAcknowledged(
          new RelayTarget.RelayAdmission(environmentId, instanceId, sourceUserId, null, null));
    }

    private RelayTarget.AdmissionResult openByKey(byte[] subjectKey) throws Exception {
      return relayTarget.openAcknowledged(
          new RelayTarget.RelayAdmission(
              environmentId,
              instanceId,
              null,
              environmentId,
              RelayTypes.encodePublicKey(subjectKey)));
    }

    private void revoke(DaemonGrantRegistry.Entry entry) {
      recheck.set(new CountDownLatch(1));
      revocation.get().accept(entry);
    }

    private void awaitRegistryRecheck() throws InterruptedException {
      assertTrue(recheck.get().await(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void refusesAChangedInstanceBeforeOpeningTheTargetStream() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(new byte[32])));
    var connections = mock(RelayConnections.class);
    @SuppressWarnings("unchecked")
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    var environments = mock(EnvironmentRepository.class);
    RelayTarget relayTarget =
        new RelayTarget(
            connections, grants, mock(TempRelayAuthorization.class), provider, environments);

    var result =
        relayTarget.openAcknowledged(
            new RelayTarget.RelayAdmission(
                environmentId, instanceId, UUID.randomUUID(), null, null));

    assertEquals(RelayTarget.AdmissionFailure.TARGET_CHANGED, result.failure());
    verify(connections, never()).openRelay(any());
  }
}
