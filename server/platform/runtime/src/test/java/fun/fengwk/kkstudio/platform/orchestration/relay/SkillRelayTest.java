package fun.fengwk.kkstudio.platform.orchestration.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillInventory;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillPackage;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillSyncPlan;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync.Installed;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource.Asset;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/** Runs the real Noise and Mux stack against an in-process Daemon that speaks skill-sync. */
@Timeout(30)
class SkillRelayTest {
  private static final UUID FIRST = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID SECOND = UUID.fromString("70000000-0000-0000-0000-000000000002");
  // Signed UUID comparison would sort this one first.
  private static final UUID THIRD = UUID.fromString("f0000000-0000-0000-0000-000000000003");

  private final UUID environmentId = UUID.randomUUID();
  private final UUID instanceId = UUID.randomUUID();
  private final UUID ownerUser = UUID.randomUUID();
  private final HostStamp stamp = new HostStamp(new EnvironmentId(environmentId), instanceId);

  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final NodeRpc rpc = mock(NodeRpc.class);
  private final EnvironmentRegistry environmentRegistry = mock(EnvironmentRegistry.class);
  private final DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
  private final RelayTarget target = mock(RelayTarget.class);
  private final StorageBlobContentService blobs = mock(StorageBlobContentService.class);
  private final SkillPlanSource plans = mock(SkillPlanSource.class);
  private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
  private final List<AutoCloseable> resources = new ArrayList<>();

  private KeyPair studioKeys;
  private KeyPair daemonKeys;
  private SkillRelay relay;
  private MuxStream carrier;

  // What the Daemon received.
  private volatile boolean locked;
  private volatile byte[] peerKey;
  private volatile EndToEndOpen opened;
  private volatile SkillSyncPlan plan;
  private final List<byte[]> archives = new ArrayList<>();
  private final CompletableFuture<byte[]> sentInsteadOfPlan = new CompletableFuture<>();
  private final CompletableFuture<Void> daemonEnded = new CompletableFuture<>();

  @BeforeEach
  void setUp() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");
    studioKeys = generator.generateKeyPair();
    daemonKeys = generator.generateKeyPair();
    when(routes.route(stamp)).thenReturn(ClusterOwnerRoute.local(UUID.randomUUID()));
    when(environmentRegistry.supportsReadyCapability(stamp.environmentId(), instanceId, "file"))
        .thenReturn(true);
    when(registry.upsert(any(), any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(registry.revoke(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
    relay = relay(Duration.ofSeconds(20));
  }

  @AfterEach
  void tearDown() throws Exception {
    timers.shutdownNow();
    for (AutoCloseable resource : resources) {
      resource.close();
    }
  }

  @Test
  void installsOnlyMissingOrOutdatedRequiredSkillsInIdOrderUnderAStudioOnlyGrant()
      throws Exception {
    byte[] large = content(3, 300_000);
    byte[] small = content(1, 10);
    Asset outdated = asset(THIRD, "third", large);
    Asset missing = asset(FIRST, "first", small);
    Asset unrelated = asset(SECOND, "second", content(2, 20));
    when(plans.allowed(environmentId))
        .thenAnswer(
            call -> {
              assertTrue(locked, "The keep list must be read under the Daemon's lock");
              return List.of(outdated, unrelated, missing);
            });
    SkillPackage staleSecond = item(SECOND, "second", content(9, 5));
    SkillPackage revoked = item(UUID.randomUUID(), "revoked", content(8, 5));
    daemon(
        inventory(revoked, item(THIRD, "third", content(7, 5)), staleSecond),
        received ->
            inventory(item(FIRST, "first", small), staleSecond, item(THIRD, "third", large)));

    List<Installed> installed = relay.sync(stamp, List.of(THIRD, FIRST, THIRD), false);

    assertEquals(List.of(FIRST, SECOND, THIRD), installed.stream().map(Installed::id).toList());
    assertEquals(new Installed(THIRD, "third", sha256(large), large.length), installed.getLast());
    assertEquals(List.of(SECOND.toString(), THIRD.toString()), plan.getRetainIdsList());
    assertEquals(
        List.of(item(FIRST, "first", small), item(THIRD, "third", large)), plan.getInstallList());
    assertArrayEquals(small, archives.get(0));
    assertArrayEquals(large, archives.get(1));

    ArgumentCaptor<Grant> grant = ArgumentCaptor.forClass(Grant.class);
    ArgumentCaptor<DaemonGrantRegistry.Owner> holder =
        ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(registry)
        .upsert(
            eq(stamp.environmentId()),
            eq(instanceId.toString()),
            holder.capture(),
            grant.capture());
    assertEquals(ownerUser, holder.getValue().userId());
    assertNull(holder.getValue().loginSessionId());
    var key = grant.getValue().getKey();
    assertArrayEquals(rawPublic(studioKeys), key.getSubjectKey().toByteArray());
    assertArrayEquals(rawPublic(studioKeys), peerKey);
    assertTrue(FileStreamGrant.parseFrom(grant.getValue().getParams()).hasSkill());
    assertEquals(key.getReference(), opened.getReference());
    assertEquals(
        FileOpen.newBuilder().setMode("skill-sync").build(),
        FileOpen.parseFrom(opened.getParams()));
    assertGrantRevoked();
  }

  @Test
  void refreshUpdatesInstalledAllowedSkillsButInstallsNothingNew() throws Exception {
    byte[] latest = content(1, 30);
    List<Asset> allowed =
        List.of(asset(FIRST, "first", latest), asset(SECOND, "second", content(2, 20)));
    when(plans.allowed(environmentId)).thenReturn(allowed);
    daemon(
        inventory(item(FIRST, "first", content(9, 5))),
        received -> inventory(item(FIRST, "first", latest)));

    List<Installed> installed = relay.sync(stamp, List.of(), true);

    assertEquals(1, installed.size());
    assertEquals(List.of(item(FIRST, "first", latest)), plan.getInstallList());
  }

  @Test
  void acceptsAnEmptyInventoryAndSendsAnEmptyPlan() throws Exception {
    when(plans.allowed(environmentId)).thenReturn(List.of());
    daemon(inventory(), received -> inventory());

    assertEquals(List.of(), relay.sync(stamp, List.of(), true));

    assertEquals(SkillSyncPlan.getDefaultInstance(), plan);
    verifyNoInteractions(blobs);
  }

  @Test
  void listsTheFirstInventoryByEndingTheStreamWithoutAPlan() throws Exception {
    byte[] archive = content(1, 10);
    listingDaemon(inventory(item(FIRST, "first", archive)));

    assertEquals(
        List.of(new Installed(FIRST, "first", sha256(archive), archive.length)),
        relay.installed(stamp));

    // Not even an empty plan: its zero length prefix would delete every skill.
    assertEquals(0, sentInsteadOfPlan.get(5, TimeUnit.SECONDS).length);
    assertEquals(
        FileOpen.newBuilder().setMode("skill-sync").build(),
        FileOpen.parseFrom(opened.getParams()));
    verifyNoInteractions(plans, blobs);
    assertGrantRevoked();
  }

  @Test
  void failsTheListingUnlessTheDaemonEndsTheStreamCleanly() throws Exception {
    serve(
        file -> {
          acknowledge(file);
          write(file, inventory());
          file.input().readAllBytes();
          write(file, inventory());
          file.output().close();
        });
    assertEquals(SkillRelay.UNAVAILABLE, listFailure().reason());

    serve(
        file -> {
          acknowledge(file);
          write(file, inventory());
          file.input().readAllBytes();
          file.close();
        });
    assertEquals(SkillRelay.UNAVAILABLE, listFailure().reason());
  }

  @Test
  void anotherNodeListsThroughTheOwner() throws Exception {
    byte[] archive = content(1, 10);
    listingDaemon(inventory(item(FIRST, "first", archive)));
    Remote remote = remote();

    assertEquals(
        List.of(new Installed(FIRST, "first", sha256(archive), archive.length)),
        remote.relay().installed(stamp));

    verify(remote.routes()).requireCurrent(stamp);
    verifyNoInteractions(remote.untouched());
    verifyNoInteractions(plans, blobs);

    doThrow(EnvironmentHostQueries.stale("moved")).when(routes).requireLocal(stamp);
    DomainException stale =
        assertThrows(DomainException.class, () -> remote.relay().installed(stamp));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, stale.reason());
  }

  @Test
  void refusesARequiredSkillThatIsNotAllowedBeforeChangingTheHost() throws Exception {
    when(plans.allowed(environmentId)).thenReturn(List.of());
    daemon(inventory(item(FIRST, "first", content(1, 5))), received -> inventory());

    DomainException denied = failure(List.of(FIRST));

    assertEquals(SkillRelay.NOT_ALLOWED, denied.reason());
    assertTrue(denied.getMessage().contains("first"));
    assertNoPlan();
    assertGrantRevoked();
  }

  @Test
  void namesTheSkillAndCodeWhenTheDaemonCannotInstallOrRemove() throws Exception {
    allowFirst(content(1, 10));
    daemon(
        inventory(),
        received ->
            SkillInventory.newBuilder()
                .setFailedId(FIRST.toString())
                .setErrorCode("INVALID_PACKAGE")
                .build());

    DomainException failed = failure(List.of(FIRST));

    assertEquals(SkillRelay.INSTALL_FAILED, failed.reason());
    assertTrue(failed.getMessage().endsWith("skill first: INVALID_PACKAGE"), failed.getMessage());
    assertGrantRevoked();
  }

  @Test
  void neverRepeatsAnUnsafeDaemonErrorCode() throws Exception {
    allowFirst(content(1, 10));
    daemon(
        inventory(),
        received ->
            SkillInventory.newBuilder()
                .setFailedId(FIRST.toString())
                .setErrorCode("open /home/user/token")
                .build());

    DomainException failed = failure(List.of(FIRST));

    assertEquals(SkillRelay.UNAVAILABLE, failed.reason());
    assertFalse(failed.getMessage().contains("/home"));
  }

  @Test
  void rejectsAFinalInventoryThatStillHasAForbiddenSkillOrLacksARequiredOne() throws Exception {
    byte[] archive = content(1, 10);
    allowFirst(archive);
    SkillPackage forbidden = item(SECOND, "second", content(2, 5));
    daemon(inventory(forbidden), received -> inventory(item(FIRST, "first", archive), forbidden));
    DomainException kept = failure(List.of(FIRST));
    assertEquals(SkillRelay.INSTALL_FAILED, kept.reason());
    assertTrue(kept.getMessage().contains("second was not removed"), kept.getMessage());

    allowFirst(archive);
    daemon(inventory(), received -> inventory(item(FIRST, "first", content(4, 10))));
    DomainException wrong = failure(List.of(FIRST));
    assertEquals(SkillRelay.INSTALL_FAILED, wrong.reason());
    assertTrue(wrong.getMessage().contains("first was not installed"), wrong.getMessage());
  }

  @Test
  void stopsWhenStoredBytesDoNotMatchTheDeclaredPackage() throws Exception {
    byte[] archive = content(1, 10);
    Asset asset = asset(FIRST, "first", archive);
    when(plans.allowed(environmentId)).thenReturn(List.of(asset));
    for (byte[] corrupt :
        List.of(content(2, 10), Arrays.copyOf(archive, 9), Arrays.copyOf(archive, 11))) {
      stubBlob(asset.blobId(), new ByteArrayInputStream(corrupt));
      daemon(inventory(), received -> inventory(item(FIRST, "first", archive)));

      DomainException failed = failure(List.of(FIRST));

      assertEquals(SkillRelay.PACKAGE_INVALID, failed.reason());
      assertTrue(failed.getMessage().contains("first"));
    }
  }

  @Test
  void rejectsAnOversizedPackageBeforeSendingThePlan() throws Exception {
    when(plans.allowed(environmentId))
        .thenReturn(
            List.of(new Asset(FIRST, "first", UUID.randomUUID(), "0".repeat(64), (17L << 20) + 1)));
    daemon(inventory(), received -> inventory());

    assertEquals(SkillRelay.PACKAGE_INVALID, failure(List.of(FIRST)).reason());
    assertNoPlan();
    verifyNoInteractions(blobs);
  }

  @Test
  void reportsAStorageFailureSeparatelyFromTheDaemonConnection() throws Exception {
    Asset asset = asset(FIRST, "first", content(1, 10));
    when(plans.allowed(environmentId)).thenReturn(List.of(asset));
    doThrow(new StorageReadTimeoutException("blob read timed out: secret/object-key"))
        .when(blobs)
        .withBlobStream(eq(asset.blobId()), any(ReadDeadline.class), any());
    daemon(inventory(), received -> inventory());

    DomainException failed = failure(List.of(FIRST));

    assertEquals(SkillRelay.PACKAGE_UNAVAILABLE, failed.reason());
    assertTrue(failed.getMessage().contains("first"));
    assertFalse(failed.getMessage().contains("object-key"));
    assertGrantRevoked();
  }

  @Test
  void namesTheSkillBeingSentWhenTheDaemonBreaksOff() throws Exception {
    // More than every flow-control window, so the write must observe the reset.
    byte[] archive = content(1, 8 << 20);
    allowFirst(archive);
    serve(
        file -> {
          acknowledge(file);
          write(file, inventory());
          plan = SkillSyncPlan.parseFrom(readMessage(file));
          file.close();
        });

    DomainException failed = failure(List.of(FIRST));

    assertEquals(SkillRelay.UNAVAILABLE, failed.reason());
    assertTrue(failed.getMessage().contains("first"), failed.getMessage());
    assertGrantRevoked();
  }

  @Test
  void closesTheCarrierAndRevokesTheGrantWhenTheDaemonNeverAnswers() throws Exception {
    relay = relay(Duration.ofMillis(500));
    CompletableFuture<IOException> ended = new CompletableFuture<>();
    serve(
        file -> {
          // Another synchronization holds the lock: no OPEN_ACK until the stream ends.
          try {
            file.input().read();
          } catch (IOException closed) {
            ended.complete(closed);
          }
        });

    DomainException failed = failure(List.of());

    assertEquals(SkillRelay.TIMEOUT, failed.reason());
    ended.get(5, TimeUnit.SECONDS);
    assertThrows(IOException.class, () -> carrier.output().write(1));
    verify(plans, never()).allowed(any());
    assertGrantRevoked();
  }

  @Test
  void issuesNoGrantForAnOutdatedOrReplacedDaemon() throws Exception {
    when(environmentRegistry.supportsReadyCapability(stamp.environmentId(), instanceId, "file"))
        .thenReturn(false);
    assertEquals(SkillRelay.UNSUPPORTED, failure(List.of()).reason());

    doThrow(EnvironmentHostQueries.stale("changed")).when(routes).requireLocal(stamp);
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, failure(List.of()).reason());

    verify(registry, never()).upsert(any(), any(), any(), any());
    verify(target, never()).openAcknowledged(any());
  }

  @Test
  void failsWithoutOpeningAStreamWhenTheDaemonDoesNotAcceptTheGrant() throws Exception {
    when(registry.upsert(any(), any(), any(), any()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("closed")));

    assertEquals(SkillRelay.UNAVAILABLE, failure(List.of()).reason());
    verify(target, never()).openAcknowledged(any());
  }

  @Test
  void refusesToRunInsideATransaction() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThrows(IllegalStateException.class, () -> relay.sync(stamp, List.of(), false));
      assertThrows(IllegalStateException.class, () -> relay.installed(stamp));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
    verifyNoInteractions(routes, registry);
  }

  @Test
  void anotherNodeForwardsOnlyTheRequestAndReceivesTheOwnersInstalledList() throws Exception {
    byte[] archive = content(1, 10);
    allowFirst(archive);
    daemon(inventory(), received -> inventory(item(FIRST, "first", archive)));
    Remote remote = remote();

    List<Installed> installed = remote.relay().sync(stamp, List.of(FIRST), false);

    assertEquals(
        List.of(new Installed(FIRST, "first", sha256(archive), archive.length)), installed);
    assertArrayEquals(archive, archives.getFirst());
    assertEquals(
        new SkillRelay.Request(environmentId, instanceId, List.of(FIRST), false),
        remote.lastRequest().get());
    verify(remote.routes()).requireCurrent(stamp);
    verifyNoInteractions(remote.untouched());
  }

  @Test
  void anotherNodeKeepsTheOwnersReasonAndSkillName() throws Exception {
    when(plans.allowed(environmentId)).thenReturn(List.of());
    daemon(inventory(item(FIRST, "first", content(1, 5))), received -> inventory());
    Remote remote = remote();

    DomainException denied =
        assertThrows(
            DomainException.class, () -> remote.relay().sync(stamp, List.of(FIRST), false));
    assertEquals(SkillRelay.NOT_ALLOWED, denied.reason());
    assertEquals(DomainErrorCode.FORBIDDEN, denied.code());
    assertTrue(denied.getMessage().contains("first"));

    // The owner moved after the caller resolved the route: never served by the wrong node.
    doThrow(EnvironmentHostQueries.stale("moved")).when(routes).requireLocal(stamp);
    DomainException stale =
        assertThrows(DomainException.class, () -> remote.relay().sync(stamp, List.of(), false));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_STALE, stale.reason());
  }

  private record Remote(
      SkillRelay relay,
      EnvironmentHostRoutes routes,
      CompletableFuture<SkillRelay.Request> lastRequest,
      Object[] untouched) {}

  /** A second node whose RPC carries JSON to the handler registered by the owner's relay. */
  @SuppressWarnings("unchecked")
  private Remote remote() throws Exception {
    ArgumentCaptor<NodeRpc.Handler<SkillRelay.Request, SkillRelay.Response>> handler =
        ArgumentCaptor.forClass(NodeRpc.Handler.class);
    verify(rpc, atLeastOnce()).register(eq(SkillRelay.SYNC), handler.capture());
    UUID ownerNode = UUID.randomUUID();
    var remoteRoutes = mock(EnvironmentHostRoutes.class);
    when(remoteRoutes.route(stamp))
        .thenReturn(ClusterOwnerRoute.remote(ownerNode, URI.create("https://owner")));
    var remoteRpc = mock(NodeRpc.class);
    var json = JsonMapper.builder().build();
    var lastRequest = new CompletableFuture<SkillRelay.Request>();
    when(remoteRpc.call(eq(ownerNode), eq(SkillRelay.SYNC), any(), any()))
        .thenAnswer(
            call -> {
              var request =
                  json.readValue(
                      json.writeValueAsBytes(call.getArgument(2)), SkillRelay.Request.class);
              lastRequest.complete(request);
              var response = handler.getValue().handle(UUID.randomUUID(), request);
              return json.readValue(json.writeValueAsBytes(response), SkillRelay.Response.class);
            });
    ArgumentCaptor<NodeRpc.Handler<SkillRelay.ListRequest, SkillRelay.Response>> listHandler =
        ArgumentCaptor.forClass(NodeRpc.Handler.class);
    verify(rpc, atLeastOnce()).register(eq(SkillRelay.LIST), listHandler.capture());
    when(remoteRpc.call(eq(ownerNode), eq(SkillRelay.LIST), any(), any()))
        .thenAnswer(
            call -> {
              var request =
                  json.readValue(
                      json.writeValueAsBytes(call.getArgument(2)), SkillRelay.ListRequest.class);
              var response = listHandler.getValue().handle(UUID.randomUUID(), request);
              return json.readValue(json.writeValueAsBytes(response), SkillRelay.Response.class);
            });
    var remoteTarget = mock(RelayTarget.class);
    var remoteBlobs = mock(StorageBlobContentService.class);
    var remotePlans = mock(SkillPlanSource.class);
    var remoteKeys = mock(StudioNoiseKeys.class);
    var remoteRelay =
        new SkillRelay(
            remoteRoutes,
            remoteRpc,
            mock(EnvironmentRegistry.class),
            mock(EnvironmentRepository.class),
            mock(RelayGrants.class),
            mock(ObjectProvider.class),
            remoteTarget,
            remoteKeys,
            remoteBlobs,
            remotePlans,
            timers,
            Duration.ofSeconds(20));
    return new Remote(
        remoteRelay,
        remoteRoutes,
        lastRequest,
        new Object[] {remoteTarget, remoteBlobs, remotePlans, remoteKeys});
  }

  @SuppressWarnings("unchecked")
  private SkillRelay relay(Duration timeout) {
    var environments = mock(EnvironmentRepository.class);
    Environment environment = new Environment();
    environment.setOwnerUserId(ownerUser);
    when(environments.getById(environmentId)).thenReturn(environment);
    var grants = mock(RelayGrants.class);
    when(grants.readyDaemon(environmentId))
        .thenReturn(
            new Daemon(
                environmentId,
                instanceId,
                UUID.randomUUID(),
                RelayTypes.encodePublicKey(rawPublic(daemonKeys))));
    var server = mock(EnvironmentDaemonServer.class);
    when(server.grantRegistry()).thenReturn(registry);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(server);
    var keys = mock(StudioNoiseKeys.class);
    when(keys.publicKey()).thenReturn(rawPublic(studioKeys));
    when(keys.privateKey()).thenReturn(studioKeys.getPrivate());
    return new SkillRelay(
        routes,
        rpc,
        environmentRegistry,
        environments,
        grants,
        provider,
        target,
        keys,
        blobs,
        plans,
        timers,
        timeout);
  }

  private DomainException failure(List<UUID> required) {
    return assertThrows(DomainException.class, () -> relay.sync(stamp, required, false));
  }

  private DomainException listFailure() {
    return assertThrows(DomainException.class, () -> relay.installed(stamp));
  }

  private void allowFirst(byte[] archive) {
    Asset asset = asset(FIRST, "first", archive);
    when(plans.allowed(environmentId)).thenReturn(List.of(asset));
  }

  /** The Daemon ended its side without ever reading a complete plan. */
  private void assertNoPlan() {
    daemonEnded.orTimeout(5, TimeUnit.SECONDS).join();
    assertNull(plan);
  }

  private void assertGrantRevoked() {
    ArgumentCaptor<DaemonGrantRegistry.Owner> holder =
        ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    ArgumentCaptor<Grant> grant = ArgumentCaptor.forClass(Grant.class);
    verify(registry).upsert(any(), any(), holder.capture(), grant.capture());
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Predicate<DaemonGrantRegistry.Entry>> selected =
        ArgumentCaptor.forClass(Predicate.class);
    verify(registry)
        .revoke(eq(stamp.environmentId()), eq(instanceId.toString()), selected.capture());
    verify(registry).setHolderPresent(holder.getValue(), false);
    var issued =
        new DaemonGrantRegistry.Entry(
            stamp.environmentId(), instanceId.toString(), holder.getValue(), grant.getValue());
    var otherOwner = new DaemonGrantRegistry.Owner(ownerUser, null, UUID.randomUUID());
    assertNotEquals(otherOwner, holder.getValue());
    assertTrue(selected.getValue().test(issued));
    assertFalse(
        selected
            .getValue()
            .test(
                new DaemonGrantRegistry.Entry(
                    stamp.environmentId(), instanceId.toString(), otherOwner, grant.getValue())));
  }

  private Asset asset(UUID id, String name, byte[] archive) {
    UUID blob = UUID.randomUUID();
    stubBlob(blob, new ByteArrayInputStream(archive));
    return new Asset(id, name, blob, sha256(archive), archive.length);
  }

  private void stubBlob(UUID blob, InputStream content) {
    doAnswer(call -> ((Function<InputStream, Object>) call.getArgument(2)).apply(content))
        .when(blobs)
        .withBlobStream(eq(blob), any(ReadDeadline.class), any());
  }

  /** A Daemon that follows the protocol and answers a complete plan with {@code result}. */
  private void daemon(SkillInventory before, Function<SkillSyncPlan, SkillInventory> result)
      throws Exception {
    serve(
        file -> {
          acknowledge(file);
          locked = true;
          write(file, before);
          plan = SkillSyncPlan.parseFrom(readMessage(file));
          for (SkillPackage item : plan.getInstallList()) {
            byte[] archive = file.input().readNBytes((int) item.getSize());
            if (archive.length != item.getSize()) {
              throw new IOException("Truncated package");
            }
            archives.add(archive);
          }
          if (file.input().read() != -1) {
            throw new IOException("Expected FIN");
          }
          write(file, result.apply(plan));
          file.output().close();
        });
  }

  /** A Daemon that answers FIN in place of a plan with FIN. */
  private void listingDaemon(SkillInventory installed) throws Exception {
    serve(
        file -> {
          acknowledge(file);
          write(file, installed);
          sentInsteadOfPlan.complete(file.input().readAllBytes());
          file.output().close();
        });
  }

  @FunctionalInterface
  private interface FileHandler {
    void serve(MuxStream file) throws IOException;
  }

  private void serve(FileHandler handler) throws Exception {
    SocketTransport[] pair = SocketTransport.pair();
    MuxSession studio = MuxSession.plaintext(pair[0], true);
    MuxSession host = MuxSession.plaintext(pair[1], false);
    resources.addAll(List.of(studio, host));
    studio.awaitReady();
    carrier = studio.open("relay", 1, new byte[0]);
    MuxStream relayed = host.accept();
    relayed.acknowledge(new byte[0]);
    carrier.awaitAcknowledgment();
    doAnswer(
            call -> {
              RelayTarget.RelayAdmission request = call.getArgument(0);
              assertEquals(environmentId, request.environmentId());
              assertEquals(instanceId, request.daemonInstanceId());
              assertNull(request.sourceUserId());
              assertEquals(RelayTypes.encodePublicKey(rawPublic(studioKeys)), request.sourceKey());
              return new RelayTarget.AdmissionResult(carrier, null);
            })
        .when(target)
        .openAcknowledged(any());
    Thread.startVirtualThread(
        () -> {
          try (var session = MuxSession.respondNoise(relayed, daemonKeys.getPrivate())) {
            peerKey = session.awaitAuthentication().peerStatic();
            session.authenticate(new byte[0]);
            MuxStream file = session.accept();
            assertEquals("file", file.name());
            opened = EndToEndOpen.parseFrom(file.parameters());
            handler.serve(file);
            // Keep the session until Studio has read the reply and closes it.
            session.accept();
          } catch (IOException ended) {
            // Studio closed the session, or the scripted failure ended it.
          } finally {
            daemonEnded.complete(null);
          }
        });
  }

  private static void acknowledge(MuxStream file) throws IOException {
    file.acknowledge(FileReply.newBuilder().setStatus("READY").build().toByteArray());
  }

  private static void write(MuxStream file, SkillInventory inventory) throws IOException {
    var output = new DataOutputStream(file.output());
    byte[] body = inventory.toByteArray();
    output.writeInt(body.length);
    output.write(body);
    output.flush();
  }

  private static byte[] readMessage(MuxStream file) throws IOException {
    var input = new DataInputStream(file.input());
    byte[] body = new byte[input.readInt()];
    input.readFully(body);
    return body;
  }

  private static SkillInventory inventory(SkillPackage... items) {
    return SkillInventory.newBuilder().addAllInstalled(List.of(items)).build();
  }

  private static SkillPackage item(UUID id, String name, byte[] archive) {
    return SkillPackage.newBuilder()
        .setId(id.toString())
        .setName(name)
        .setSha256(sha256(archive))
        .setSize(archive.length)
        .build();
  }

  private static byte[] content(int seed, int size) {
    byte[] bytes = new byte[size];
    new Random(seed).nextBytes(bytes);
    return bytes;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (Exception impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static byte[] rawPublic(KeyPair keys) {
    byte[] encoded = keys.getPublic().getEncoded();
    return Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
  }

  private record SocketTransport(Socket socket) implements MuxTransport {
    static SocketTransport[] pair() throws IOException {
      InetAddress local = InetAddress.getLoopbackAddress();
      try (ServerSocket listener = new ServerSocket(0, 1, local)) {
        Socket client = new Socket(local, listener.getLocalPort());
        return new SocketTransport[] {
          new SocketTransport(client), new SocketTransport(listener.accept())
        };
      }
    }

    @Override
    public InputStream input() {
      try {
        return socket.getInputStream();
      } catch (IOException closed) {
        throw new IllegalStateException(closed);
      }
    }

    @Override
    public OutputStream output() {
      try {
        return socket.getOutputStream();
      } catch (IOException closed) {
        throw new IllegalStateException(closed);
      }
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }
  }
}
