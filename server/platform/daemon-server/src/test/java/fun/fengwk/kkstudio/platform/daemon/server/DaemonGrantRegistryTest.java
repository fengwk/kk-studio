package fun.fengwk.kkstudio.platform.daemon.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileCopyGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantUpdate;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

class DaemonGrantRegistryTest {

  /** 时限远大于单个用例的执行时间；验证到期行为的用例自行换成短时限。 */
  private DaemonGrantRegistry registry =
      new DaemonGrantRegistry(Duration.ofSeconds(10), Duration.ofMinutes(10));

  private final EnvironmentId environmentId = EnvironmentId.of(9117L);
  private final String instanceId = UUID.randomUUID().toString();
  private final DaemonGrantRegistry.Owner owner =
      new DaemonGrantRegistry.Owner(9024L, new UUID(0, 7001), UUID.randomUUID());
  private final List<Envelope> sent = new CopyOnWriteArrayList<>();
  private final DaemonGrantRegistry.Sender sender =
      envelope -> {
        sent.add(envelope);
        return DaemonOfferResult.ACCEPTED;
      };

  @AfterEach
  void closeRegistry() {
    registry.close();
  }

  @Test
  void streamGrantIsNotAdmittedUntilAckAndImpliedConnectionGrantIsAdded() {
    bind();
    byte[] staticKey = {1, 2, 3};
    Grant stream = grant("file", "operation-1", staticKey);

    var result = registry.upsert(environmentId, instanceId, owner, stream);

    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    GrantUpdate update = sent.getFirst().getGrantUpdate();
    assertEquals(2, update.getGrantsCount());
    assertEquals("file", update.getGrants(0).getKey().getStreamType());
    assertEquals("", update.getGrants(1).getKey().getStreamType());
    acknowledge(update.getSequence());
    result.toCompletableFuture().join();

    assertTrue(
        registry
            .find(
                environmentId,
                instanceId,
                entry ->
                    entry.grant().getKey().getStreamType().isEmpty()
                        && entry.owner().userId().equals(owner.userId()))
            .isPresent());
    assertTrue(
        registry
            .find(
                environmentId,
                instanceId,
                entry ->
                    entry.grant().getKey().getStreamType().isEmpty()
                        && entry
                            .grant()
                            .getKey()
                            .getSubjectKey()
                            .equals(ByteString.copyFrom(staticKey)))
            .isPresent());
    assertEquals(2, registry.entries(environmentId, instanceId).size());
  }

  @Test
  void acknowledgementTimeoutRevokesLateAppliedGrant() throws InterruptedException {
    useTimeouts(Duration.ofMillis(40), Duration.ofMinutes(10));
    var result =
        registry.upsert(environmentId, instanceId, owner, grant("exec", "run-1", new byte[] {4}));

    assertThrows(CompletionException.class, () -> result.toCompletableFuture().join());
    awaitSentCount(2);
    GrantUpdate original = sent.get(0).getGrantUpdate();
    GrantUpdate compensation = sent.get(1).getGrantUpdate();
    assertEquals(2, compensation.getRevokedCount());

    acknowledge(original.getSequence());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    acknowledge(compensation.getSequence());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
  }

  @Test
  void endingExecutionBeforeGrantAckPreventsLateGrantResurrection() throws InterruptedException {
    bind();
    var upsert =
        registry.upsert(
            environmentId, instanceId, owner, grant("exec", "run-ended", new byte[] {4}));
    registry.endExecutionOwner(environmentId, instanceId, owner).toCompletableFuture().join();
    assertThrows(
        CompletionException.class,
        () ->
            registry
                .upsert(environmentId, instanceId, owner, grant("exec", "later", new byte[] {4}))
                .toCompletableFuture()
                .join());

    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    assertThrows(CompletionException.class, () -> upsert.toCompletableFuture().join());
    awaitSentCount(2);
    GrantUpdate compensation = sent.getLast().getGrantUpdate();
    assertEquals(2, compensation.getRevokedCount());
    acknowledge(compensation.getSequence());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
  }

  @Test
  void revokingLastStreamAlsoRevokesItsConnectionGrant() throws InterruptedException {
    bind();
    var result =
        registry.upsert(
            environmentId, instanceId, owner, grant("ide-data", "view-1", new byte[] {5}));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    result.toCompletableFuture().join();

    List<DaemonGrantRegistry.Entry> revokedEntries = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revokedEntries::add);
    var revoked =
        registry.revoke(
            environmentId,
            instanceId,
            entry -> entry.grant().getKey().getStreamType().equals("ide-data"));
    GrantUpdate update = sent.getLast().getGrantUpdate();
    assertEquals(2, update.getRevokedCount());
    acknowledge(update.getSequence());
    revoked.toCompletableFuture().join();

    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    awaitRevocations(revokedEntries, 2);
    assertEquals(2, revokedEntries.size());
  }

  @Test
  void endingOneOfTwoHoldersRetainsConnectionUntilLastStreamEnds() {
    bind();
    byte[] subjectKey = new byte[32];
    var firstOwner =
        new DaemonGrantRegistry.Owner(owner.userId(), owner.loginSessionId(), UUID.randomUUID());
    var secondOwner =
        new DaemonGrantRegistry.Owner(owner.userId(), owner.loginSessionId(), UUID.randomUUID());

    var first =
        registry.upsert(
            environmentId, instanceId, firstOwner, grant("file", "first-holder", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    first.toCompletableFuture().join();
    var second =
        registry.upsert(
            environmentId, instanceId, secondOwner, grant("exec", "last-upsert", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    second.toCompletableFuture().join();

    var endedLastUpsert = registry.endExecutionOwner(environmentId, instanceId, secondOwner);
    GrantUpdate lastUpsertRevoke = sent.getLast().getGrantUpdate();
    assertEquals(1, lastUpsertRevoke.getRevokedCount());
    assertEquals("last-upsert", lastUpsertRevoke.getRevoked(0).getReference());
    acknowledge(lastUpsertRevoke.getSequence());
    endedLastUpsert.toCompletableFuture().join();
    assertEquals(2, registry.entries(environmentId, instanceId).size());

    var endedLastOwner = registry.endExecutionOwner(environmentId, instanceId, firstOwner);
    GrantUpdate lastOwnerRevoke = sent.getLast().getGrantUpdate();
    assertEquals(2, lastOwnerRevoke.getRevokedCount());
    assertEquals("first-holder", lastOwnerRevoke.getRevoked(0).getReference());
    assertEquals("", lastOwnerRevoke.getRevoked(1).getStreamType());
    acknowledge(lastOwnerRevoke.getSequence());
    endedLastOwner.toCompletableFuture().join();
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
  }

  @Test
  void overlappingRevokesRemoveConnectionWithLastStream() {
    captureTimeouts();
    byte[] key = {1};
    Grant first = grant("file", "first", key);
    Grant second = grant("exec", "second", key);
    var other = new DaemonGrantRegistry.Owner(owner.userId(), null, UUID.randomUUID());
    admit(first);
    registry.upsert(environmentId, instanceId, other, second);
    acknowledge(2);

    registry.revoke(environmentId, instanceId, entry -> entry.owner().equals(owner));
    registry.revoke(environmentId, instanceId, entry -> entry.owner().equals(other));
    assertEquals(List.of(first.getKey()), sent.get(2).getGrantUpdate().getRevokedList());
    assertEquals(
        List.of(second.getKey(), grant("", "", key).getKey()),
        sent.get(3).getGrantUpdate().getRevokedList());
    acknowledge(3);
    assertTrue(
        registry
            .find(
                environmentId,
                instanceId,
                entry ->
                    entry.grant().getKey().getStreamType().isEmpty()
                        && entry.grant().getKey().getSubjectKey().equals(ByteString.copyFrom(key)))
            .isPresent());
    acknowledge(4);
    assertTrue(registry.entries().isEmpty());
  }

  @Test
  void latestUpsertAfterRevokeProtectsConnectionAndReplacementStream() {
    captureTimeouts();
    byte[] key = {1};
    Grant first = grant("file", "first", key);
    Grant second = grant("exec", "second", key);
    admit(first);
    admit(second);
    registry.revoke(environmentId, instanceId, entry -> entry.grant().equals(first));
    var other = new DaemonGrantRegistry.Owner(owner.userId(), null, UUID.randomUUID());
    var replacement = registry.upsert(environmentId, instanceId, other, first);
    registry.revoke(environmentId, instanceId, entry -> entry.owner().equals(owner));
    assertEquals(List.of(second.getKey()), sent.getLast().getGrantUpdate().getRevokedList());
    acknowledge(3);
    acknowledge(4);
    acknowledge(5);
    replacement.toCompletableFuture().join();
    assertEquals(2, registry.entries().size());
    assertTrue(registry.entries().stream().allMatch(entry -> entry.owner().equals(other)));
  }

  @Test
  void detachedUpsertNoLongerProtectsConnectionForQueuedRevoke() {
    captureTimeouts();
    byte[] key = {1};
    Grant first = grant("file", "first", key);
    admit(first);
    registry.upsert(environmentId, instanceId, owner, grant("exec", "pending", key));
    registry.revoke(environmentId, instanceId, entry -> entry.grant().equals(first));
    assertEquals(List.of(first.getKey()), sent.getLast().getGrantUpdate().getRevokedList());
    registry.unbind(environmentId, instanceId, sender);
    assertTrue(registry.entries().isEmpty());
    assertThrows(IllegalStateException.class, () -> acknowledge(2));
  }

  @Test
  void compensationDoesNotRetainConnectionForStreamBeingRevoked() {
    var timers = captureTimeouts();
    byte[] key = {1};
    Grant first = grant("file", "first", key);
    Grant second = grant("exec", "second", key);
    admit(first);
    registry.upsert(environmentId, instanceId, owner, second);
    registry.revoke(environmentId, instanceId, entry -> entry.grant().equals(first));
    assertEquals(List.of(first.getKey()), sent.getLast().getGrantUpdate().getRevokedList());
    timers.get(1).run();
    assertEquals(
        List.of(second.getKey(), grant("", "", key).getKey()),
        sent.getLast().getGrantUpdate().getRevokedList());
    acknowledge(2);
    acknowledge(3);
    acknowledge(4);
    assertTrue(registry.entries().isEmpty());
  }

  @Test
  void revokeRetainsMatchedConnectionGrantWhileAnotherStreamIsPending() {
    bind();
    byte[] subjectKey = new byte[32];
    var first =
        registry.upsert(environmentId, instanceId, owner, grant("file", "first", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    first.toCompletableFuture().join();
    var pendingOwner =
        new DaemonGrantRegistry.Owner(owner.userId(), owner.loginSessionId(), UUID.randomUUID());
    var pending =
        registry.upsert(
            environmentId, instanceId, pendingOwner, grant("exec", "pending", subjectKey));
    long pendingSequence = sent.getLast().getGrantUpdate().getSequence();

    var revoked =
        registry.revoke(
            environmentId,
            instanceId,
            entry ->
                entry.grant().getKey().getStreamType().isEmpty()
                    || entry.grant().getKey().getReference().equals("first"));
    GrantUpdate revokeUpdate = sent.getLast().getGrantUpdate();
    assertEquals(1, revokeUpdate.getRevokedCount());
    assertEquals("first", revokeUpdate.getRevoked(0).getReference());

    acknowledge(pendingSequence);
    acknowledge(revokeUpdate.getSequence());
    pending.toCompletableFuture().join();
    revoked.toCompletableFuture().join();
    assertEquals(2, registry.entries(environmentId, instanceId).size());
  }

  @Test
  void ackDispatchDoesNotWaitForRevocationListeners() throws InterruptedException {
    bind();
    var admitted =
        registry.upsert(environmentId, instanceId, owner, grant("file", "file-1", new byte[] {3}));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    admitted.toCompletableFuture().join();
    CountDownLatch listenerEntered = new CountDownLatch(1);
    CountDownLatch releaseListener = new CountDownLatch(1);
    CountDownLatch ackReturned = new CountDownLatch(1);
    registry.addRevocationListener(
        entry -> {
          listenerEntered.countDown();
          try {
            releaseListener.await(2, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
    var revoked = registry.revoke(environmentId, instanceId, entry -> true);
    long sequence = sent.getLast().getGrantUpdate().getSequence();

    try {
      CompletableFuture.runAsync(
          () -> {
            acknowledge(sequence);
            ackReturned.countDown();
          });
      assertTrue(listenerEntered.await(1, TimeUnit.SECONDS));
      assertTrue(ackReturned.await(1, TimeUnit.SECONDS));
    } finally {
      releaseListener.countDown();
    }
    revoked.toCompletableFuture().join();
  }

  @Test
  void oversizedControlUpdateIsRejectedBeforeQueueing() {
    bind();
    byte[] oversized = new byte[16 * 1024 * 1024];
    Grant grant =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[] {6})))
            .setParams(ByteString.copyFrom(oversized))
            .build();

    var result = registry.upsert(environmentId, instanceId, owner, grant);

    assertThrows(CompletionException.class, () -> result.toCompletableFuture().join());
    assertTrue(sent.isEmpty());
  }

  @Test
  void presentHoldersRenewAndAbsentHoldersLapse() throws InterruptedException {
    useTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(1));
    var result =
        registry.upsert(environmentId, instanceId, owner, grant("exec", "run-2", new byte[] {9}));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    result.toCompletableFuture().join();
    sent.clear();

    registry.renewPresentEntries();

    GrantUpdate renewal = sent.getFirst().getGrantUpdate();
    assertEquals(2, renewal.getGrantsCount());
    acknowledge(renewal.getSequence());
    registry.setHolderPresent(owner, false);
    sent.clear();
    registry.renewPresentEntries();
    assertTrue(sent.isEmpty());

    awaitNoEntries();
  }

  private List<Runnable> captureTimeouts() {
    registry.close();
    List<Runnable> tasks = new ArrayList<>();
    registry =
        new DaemonGrantRegistry(Duration.ofSeconds(10), Duration.ofMinutes(10), 4096, tasks::add);
    bind();
    return tasks;
  }

  @Test
  void oldTimerAndSenderCannotResolveReusedSequenceAfterRebind() {
    var timers = captureTimeouts();
    Grant stream = grant("exec", "rebind", new byte[] {1});
    var old = registry.upsert(environmentId, instanceId, owner, stream).toCompletableFuture();
    DaemonGrantRegistry.Sender replacement = sender::send;
    registry.bind(environmentId, instanceId, replacement);
    assertTrue(old.isCompletedExceptionally());
    var current = registry.upsert(environmentId, instanceId, owner, stream).toCompletableFuture();
    timers.getFirst().run();
    assertFalse(current.isDone());
    assertEquals(2, sent.size());
    assertThrows(IllegalStateException.class, () -> acknowledge(1));
    assertFalse(current.isDone());
    assertTrue(registry.entries().isEmpty());
    registry.acknowledge(environmentId, instanceId, replacement, 1);
    current.join();
  }

  @Test
  void lateRenewalAckCannotRestoreTimedOutRevoke() {
    var timers = captureTimeouts();
    admit(grant("exec", "removed", new byte[] {1}));
    registry.renewPresentEntries();
    registry.revoke(environmentId, instanceId, entry -> true);
    timers.get(1).run();
    timers.get(2).run();
    assertTrue(registry.entries().isEmpty());
    acknowledge(2);
    assertTrue(registry.entries().isEmpty());
    acknowledge(3);
  }

  @Test
  void acknowledgementsNeverUndoAbsence() {
    captureTimeouts();
    Grant stream = grant("file", "absent", new byte[] {1});
    var first = registry.upsert(environmentId, instanceId, owner, stream);
    registry.setHolderPresent(owner, false);
    acknowledge(1);
    first.toCompletableFuture().join();
    registry.renewPresentEntries();
    assertEquals(1, sent.size());

    registry.setHolderPresent(owner, true);
    registry.renewPresentEntries();
    registry.setHolderPresent(owner, false);
    acknowledge(2);
    registry.resend(environmentId, instanceId, sender);
    assertEquals(2, sent.size());
  }

  @Test
  void sharedConnectionRenewalDoesNotReactivateItsAbsentOwner() {
    captureTimeouts();
    byte[] key = {1};
    Grant live = grant("file", "live", key);
    admit(live);
    var other = new DaemonGrantRegistry.Owner(owner.userId(), null, UUID.randomUUID());
    registry.upsert(environmentId, instanceId, other, grant("exec", "absent", key));
    acknowledge(2);
    registry.setHolderPresent(other, false);
    registry.resend(environmentId, instanceId, sender);
    acknowledge(3);
    registry.renewPresentEntries();
    assertEquals(
        List.of(grant("", "", key), live), sent.getLast().getGrantUpdate().getGrantsList());
  }

  @Test
  void renewalSkipsPendingEpochAndRevokeButKeepsSiblingAndConnection() {
    captureTimeouts();
    byte[] key = {1};
    Grant old = grant("ide-data", "view", key).toBuilder().setBindingEpoch(1).build();
    Grant next = old.toBuilder().setBindingEpoch(2).build();
    Grant live = grant("file", "live", key);
    admit(old);
    admit(live);
    var replacement = new DaemonGrantRegistry.Owner(owner.userId(), null, UUID.randomUUID());
    registry.upsert(environmentId, instanceId, replacement, next);
    registry.renewPresentEntries();
    assertEquals(
        List.of(grant("", "", key), live), sent.getLast().getGrantUpdate().getGrantsList());
    acknowledge(3);
    acknowledge(4);
    assertTrue(
        registry.find(environmentId, instanceId, entry -> entry.grant().equals(next)).isPresent());

    registry.revoke(environmentId, instanceId, entry -> entry.grant().equals(next));
    registry.renewPresentEntries();
    assertEquals(
        List.of(grant("", "", key), live), sent.getLast().getGrantUpdate().getGrantsList());
    acknowledge(5);
    acknowledge(6);
    assertEquals(2, registry.entries().size());
  }

  @Test
  void explicitUpsertBehindRevokeRequiresFreshAcknowledgementAndConnection() {
    captureTimeouts();
    Grant stream = grant("exec", "again", new byte[] {1});
    admit(stream);
    registry.revoke(environmentId, instanceId, entry -> true);
    registry.renewPresentEntries();
    assertEquals(2, sent.size());
    var result = registry.upsert(environmentId, instanceId, owner, stream).toCompletableFuture();
    assertFalse(result.isDone());
    assertEquals(2, sent.getLast().getGrantUpdate().getGrantsCount());
    acknowledge(2);
    acknowledge(3);
    result.join();
    registry.renewPresentEntries();
    assertEquals(2, sent.getLast().getGrantUpdate().getGrantsCount());
    assertEquals(4, sent.size());
  }

  @Test
  void rebindDoesNotReplaySupersededOrRevokedStreams() {
    captureTimeouts();
    Grant old = grant("ide-data", "view", new byte[] {1}).toBuilder().setBindingEpoch(1).build();
    Grant removed = grant("file", "removed", new byte[] {2});
    admit(old);
    admit(removed);
    registry.upsert(environmentId, instanceId, owner, old.toBuilder().setBindingEpoch(2).build());
    registry.revoke(environmentId, instanceId, entry -> entry.grant().equals(removed));
    bind();
    sent.clear();
    registry.resend(environmentId, instanceId, sender);
    assertTrue(sent.isEmpty());
  }

  @Test
  void presenceTracksOnlyInstancesWithCurrentOrPendingStreams()
      throws ReflectiveOperationException {
    captureTimeouts();
    registry.bind(environmentId, "other", sender);
    Grant stream = grant("exec", "replace", new byte[] {1});
    registry.upsert(environmentId, instanceId, owner, stream);
    registry.setHolderPresent(owner, true);
    assertEquals(List.of(owner), presentOwners());
    acknowledge(1);
    var other = new DaemonGrantRegistry.Owner(owner.userId(), null, UUID.randomUUID());
    registry.upsert(environmentId, instanceId, other, stream);
    acknowledge(2);
    assertEquals(List.of(other), presentOwners());
    registry.revoke(environmentId, instanceId, entry -> true);
    acknowledge(3);
    assertTrue(presentOwners().isEmpty());
  }

  @Test
  void timedOutUpsertDoesNotCompensateOverNewerEpoch() {
    var timers = captureTimeouts();
    Grant old = grant("ide-data", "view", new byte[] {1}).toBuilder().setBindingEpoch(1).build();
    Grant next = old.toBuilder().setBindingEpoch(2).build();
    registry.upsert(environmentId, instanceId, owner, old);
    registry.upsert(environmentId, instanceId, owner, next);
    timers.getFirst().run();
    assertEquals(2, sent.size());
    acknowledge(1);
    acknowledge(2);
    registry.renewPresentEntries();
    assertEquals(3, sent.size());
    assertTrue(sent.getLast().getGrantUpdate().getGrantsList().contains(next));
  }

  @Test
  void disconnectedRevocationIsNotResentOnRebind() {
    bind();
    admit(grant("file", "offline", new byte[] {1}));
    registry.unbind(environmentId, instanceId, sender);
    assertThrows(
        IllegalStateException.class,
        () ->
            registry.upsert(
                environmentId, instanceId, owner, grant("file", "offline", new byte[] {1})));
    registry.revoke(environmentId, instanceId, entry -> true).toCompletableFuture().join();
    bind();
    registry.resend(environmentId, instanceId, sender);
    assertEquals(1, sent.size());
    assertTrue(registry.entries().isEmpty());
  }

  @Test
  void appliedCapabilityResendIncludesPreviouslyAcknowledgedEntries() {
    bind();
    var result =
        registry.upsert(
            environmentId, instanceId, owner, grant("file", "operation-3", new byte[] {8}));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    result.toCompletableFuture().join();
    sent.clear();

    registry.resend(environmentId, instanceId, sender);

    assertEquals(MessageType.GRANT_UPDATE, sent.getFirst().getMessageType());
    assertEquals(2, sent.getFirst().getGrantUpdate().getGrantsCount());
  }

  @Test
  void connectionCloseFailsAllPendingAcknowledgements() {
    bind();
    var result =
        registry.upsert(
            environmentId, instanceId, owner, grant("file", "operation-2", new byte[] {7}));
    registry.unbind(environmentId, instanceId, sender);

    assertThrows(CompletionException.class, () -> result.toCompletableFuture().join());
    sent.clear();
    registry.resend(environmentId, instanceId, sender);
    assertTrue(sent.isEmpty());
  }

  @Test
  void aggregateRenewalResendAndRevocationBatchWithinTheFrameLimit() {
    registry.close();
    registry = new DaemonGrantRegistry(Duration.ofSeconds(5), Duration.ofMinutes(2));
    bind();
    byte[] subjectKey = new byte[32];
    String readPath = "r".repeat(4096);
    String writePath = "w".repeat(4096);
    ByteString params =
        FileStreamGrant.newBuilder()
            .setCopy(
                FileCopyGrant.newBuilder()
                    .setExecutionId(9115L)
                    .setControlId(9116L)
                    .setReadPath(readPath)
                    .setWritePath(writePath))
            .build()
            .toByteString();
    int streamCount = 2100;
    for (int i = 0; i < streamCount; i++) {
      Grant grant =
          Grant.newBuilder()
              .setKey(
                  GrantKey.newBuilder()
                      .setSubjectKey(ByteString.copyFrom(subjectKey))
                      .setStreamType("file")
                      .setReference(Long.toString(9_007_199_254_740_993L + i)))
              .setParams(params)
              .build();
      var result = registry.upsert(environmentId, instanceId, owner, grant);
      acknowledge(sent.getLast().getGrantUpdate().getSequence());
      result.toCompletableFuture().join();
    }

    sent.clear();
    registry.resend(environmentId, instanceId, sender);
    assertAggregateGrantsAreBatched(sent, streamCount + 1);
    acknowledgeAll(sent);

    sent.clear();
    registry.resend(environmentId, instanceId, sender);
    assertAggregateGrantsAreBatched(sent, streamCount + 1);
    acknowledgeAll(sent);

    sent.clear();
    var revoked = registry.revoke(environmentId, instanceId, entry -> entry.owner().equals(owner));
    GrantUpdate revokeUpdate = sent.getLast().getGrantUpdate();
    assertEquals(streamCount + 1, revokeUpdate.getRevokedCount());
    assertEquals("", revokeUpdate.getRevoked(revokeUpdate.getRevokedCount() - 1).getStreamType());
    assertTrue(
        revokeUpdate.getRevokedList().subList(0, streamCount).stream()
            .allMatch(key -> !key.getStreamType().isEmpty()));
    acknowledge(revokeUpdate.getSequence());
    revoked.toCompletableFuture().join();
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
  }

  @Test
  void revocationBatchesStreamKeysBeforeTheirConnectionKey() {
    registry.close();
    registry = new DaemonGrantRegistry(Duration.ofSeconds(5), Duration.ofMinutes(2), 200);
    bind();
    byte[] subjectKey = new byte[32];
    for (int i = 0; i < 3; i++) {
      Grant grant =
          Grant.newBuilder()
              .setKey(
                  GrantKey.newBuilder()
                      .setSubjectKey(ByteString.copyFrom(subjectKey))
                      .setStreamType("ide-data")
                      .setReference(UUID.randomUUID().toString()))
              .setBindingEpoch(1)
              .build();
      admit(grant);
    }

    sent.clear();
    var revoked = registry.revoke(environmentId, instanceId, entry -> entry.owner().equals(owner));

    assertTrue(sent.size() > 1);
    int revokedCount = 0;
    long previousSequence = 0;
    for (Envelope envelope : sent) {
      GrantUpdate update = envelope.getGrantUpdate();
      assertTrue(envelope.getSerializedSize() <= 200);
      assertTrue(update.getSequence() > previousSequence);
      previousSequence = update.getSequence();
      revokedCount += update.getRevokedCount();
    }
    GrantUpdate lastUpdate = sent.getLast().getGrantUpdate();
    assertEquals(2, lastUpdate.getRevokedCount());
    assertTrue(!lastUpdate.getRevoked(0).getStreamType().isEmpty());
    assertEquals("", lastUpdate.getRevoked(1).getStreamType());
    assertEquals(4, revokedCount);
    acknowledgeAll(sent);
    revoked.toCompletableFuture().join();
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
  }

  @Test
  void unboundInstanceStateIsReclaimedAfterItsEndedOwnerTombstoneExpires() throws Exception {
    useTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(1));
    registry.unbind(environmentId, instanceId, sender);
    assertEquals(0, instanceStateCount());

    registry.bind(environmentId, instanceId, sender);
    registry.endExecutionOwner(environmentId, instanceId, owner).toCompletableFuture().join();
    registry.unbind(environmentId, instanceId, sender);
    assertEquals(1, instanceStateCount());
    registry.bind(environmentId, instanceId, sender);
    assertThrows(
        CompletionException.class,
        () ->
            registry
                .upsert(
                    environmentId, instanceId, owner, grant("file", "still-ended", new byte[] {1}))
                .toCompletableFuture()
                .join());
    registry.unbind(environmentId, instanceId, sender);

    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (instanceStateCount() != 0) {
      assertTrue(System.nanoTime() < deadline, "ended owner tombstone did not expire");
      Thread.sleep(10);
      registry.renewPresentEntries();
    }
  }

  @Test
  void unboundRegistryReadsEmptyAndRejectsMutations() {
    try (DaemonGrantRegistry defaultRegistry = new DaemonGrantRegistry()) {
      assertTrue(defaultRegistry.entries(environmentId, instanceId).isEmpty());
    }
    try (DaemonGrantRegistry timedRegistry = new DaemonGrantRegistry(Duration.ofSeconds(1))) {
      assertTrue(timedRegistry.entries(environmentId, instanceId).isEmpty());
    }

    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    assertTrue(registry.find(environmentId, instanceId, entry -> true).isEmpty());
    assertThrows(
        IllegalStateException.class,
        () ->
            registry.upsert(environmentId, instanceId, owner, grant("file", "x", new byte[] {1})));
    assertThrows(
        IllegalStateException.class,
        () -> registry.revoke(environmentId, instanceId, entry -> true));
    assertThrows(IllegalStateException.class, () -> acknowledge(1));
  }

  @Test
  void identicalGrantIsIdempotentAndHolderPresenceControlsResend() {
    bind();
    Grant grant = grant("file", "same", new byte[] {2});
    var accepted = registry.upsert(environmentId, instanceId, owner, grant);
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    accepted.toCompletableFuture().join();
    sent.clear();

    registry.unbind(environmentId, instanceId, envelope -> DaemonOfferResult.ACCEPTED);
    registry.upsert(environmentId, instanceId, owner, grant).toCompletableFuture().join();
    assertTrue(sent.isEmpty());

    registry.setHolderPresent(owner, false);
    registry.resend(environmentId, instanceId, sender);
    assertTrue(sent.isEmpty());
    registry.setHolderPresent(owner, true);
    registry.resend(environmentId, instanceId, sender);
    assertEquals(1, sent.size());
    assertEquals(2, sent.getFirst().getGrantUpdate().getGrantsCount());
  }

  @Test
  void revokeAcknowledgementTimeoutImmediatelyRemovesAndNotifiesEntries()
      throws InterruptedException {
    var timers = captureTimeouts();
    admit(grant("file", "timed-revoke", new byte[] {3}));
    List<DaemonGrantRegistry.Entry> revokedEntries = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revokedEntries::add);

    var revoked = registry.revoke(environmentId, instanceId, entry -> true);
    timers.getLast().run();

    assertThrows(CompletionException.class, () -> revoked.toCompletableFuture().join());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    awaitRevocations(revokedEntries, 2);
    assertEquals(2, revokedEntries.size());
  }

  @Test
  void queuedGrantUpdatePassesTheControlValidatorAndAcknowledgesInOrder() {
    List<Envelope> encoded = new CopyOnWriteArrayList<>();
    DaemonGrantRegistry.Sender validatingSender =
        envelope -> {
          ControlProtocolCodec.encodeBinary(envelope);
          encoded.add(envelope);
          return DaemonOfferResult.ACCEPTED;
        };
    registry.bind(environmentId, instanceId, validatingSender);
    byte[] firstKey = new byte[32];
    byte[] secondKey = new byte[32];
    secondKey[0] = 1;
    Grant first = grant("", "", firstKey);
    Grant second = grant("", "", secondKey);
    var firstResult = registry.upsert(environmentId, instanceId, owner, first);
    var secondResult = registry.upsert(environmentId, instanceId, owner, second);

    assertEquals(2, encoded.size());
    long firstSequence = encoded.get(0).getGrantUpdate().getSequence();
    long secondSequence = encoded.get(1).getGrantUpdate().getSequence();
    assertThrows(
        IllegalStateException.class,
        () -> registry.acknowledge(environmentId, instanceId, validatingSender, secondSequence));
    registry.acknowledge(environmentId, instanceId, validatingSender, firstSequence);
    registry.acknowledge(environmentId, instanceId, validatingSender, secondSequence);
    firstResult.toCompletableFuture().join();
    secondResult.toCompletableFuture().join();
  }

  @Test
  void disablingUserRevokesEveryGrantAcrossConnectedAndDisconnectedInstances()
      throws InterruptedException {
    bind();
    byte[] userKey = new byte[] {2};
    admit(grant("file", "upload", userKey));
    admit(grant("exec", "execution", userKey));
    admit(grant("ide-data", "view", userKey));

    DaemonGrantRegistry.Owner otherUser =
        new DaemonGrantRegistry.Owner(41023L, null, UUID.randomUUID());
    var otherGrant =
        registry.upsert(
            environmentId, instanceId, otherUser, grant("file", "other", new byte[] {3}));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    otherGrant.toCompletableFuture().join();

    EnvironmentId disconnectedEnvironment = EnvironmentId.of(9118L);
    String disconnectedInstance = UUID.randomUUID().toString();
    List<Envelope> disconnectedSent = new CopyOnWriteArrayList<>();
    DaemonGrantRegistry.Sender disconnectedSender =
        envelope -> {
          disconnectedSent.add(envelope);
          return DaemonOfferResult.ACCEPTED;
        };
    registry.bind(disconnectedEnvironment, disconnectedInstance, disconnectedSender);
    var disconnectedGrant =
        registry.upsert(
            disconnectedEnvironment,
            disconnectedInstance,
            owner,
            grant("exec", "disconnected", new byte[] {4}));
    registry.acknowledge(
        disconnectedEnvironment,
        disconnectedInstance,
        disconnectedSender,
        disconnectedSent.getFirst().getGrantUpdate().getSequence());
    disconnectedGrant.toCompletableFuture().join();
    registry.unbind(disconnectedEnvironment, disconnectedInstance, disconnectedSender);

    List<DaemonGrantRegistry.Entry> revoked = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revoked::add);
    registry.disableUser(owner.userId());

    GrantUpdate update = sent.getLast().getGrantUpdate();
    assertEquals(4, update.getRevokedCount());
    assertTrue(registry.entries(disconnectedEnvironment, disconnectedInstance).isEmpty());
    assertEquals(6, registry.entries(environmentId, instanceId).size());
    acknowledge(update.getSequence());
    assertEquals(2, registry.entries(environmentId, instanceId).size());
    awaitRevocations(revoked, 6);
    assertEquals(6, revoked.size());
    assertThrows(
        CompletionException.class,
        () ->
            registry
                .upsert(environmentId, instanceId, owner, grant("file", "blocked", userKey))
                .toCompletableFuture()
                .join());

    registry.enableUser(owner.userId());
    admit(grant("file", "enabled-again", userKey));
  }

  @Test
  void disablingUserDuringGrantAckCompensatesAndBlocksLateUpserts() throws InterruptedException {
    bind();
    var pending =
        registry.upsert(environmentId, instanceId, owner, grant("file", "pending", new byte[] {5}));

    registry.disableUser(owner.userId());
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());

    assertThrows(CompletionException.class, () -> pending.toCompletableFuture().join());
    awaitSentCount(2);
    GrantUpdate compensation = sent.getLast().getGrantUpdate();
    assertEquals(2, compensation.getRevokedCount());
    acknowledge(compensation.getSequence());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    assertThrows(
        CompletionException.class,
        () ->
            registry
                .upsert(environmentId, instanceId, owner, grant("file", "blocked", new byte[] {5}))
                .toCompletableFuture()
                .join());
  }

  @Test
  void reenableBeforeAckStillCompensatesDisabledUpsert() {
    captureTimeouts();
    Grant stream = grant("file", "pending", new byte[] {5});
    var old = registry.upsert(environmentId, instanceId, owner, stream).toCompletableFuture();
    registry.disableUser(owner.userId());
    registry.enableUser(owner.userId());
    acknowledge(1);

    assertThrows(CompletionException.class, old::join);
    assertTrue(registry.entries().isEmpty());
    assertEquals(
        List.of(stream.getKey(), grant("", "", new byte[] {5}).getKey()),
        sent.getLast().getGrantUpdate().getRevokedList());
    acknowledge(2);
    registry.renewPresentEntries();
    assertEquals(2, sent.size());
  }

  @Test
  void disabledUpsertAckDoesNotRevokeNewEpochAfterReenable() {
    captureTimeouts();
    Grant stream = grant("ide-data", "view", new byte[] {1}).toBuilder().setBindingEpoch(1).build();
    Grant next = stream.toBuilder().setBindingEpoch(2).build();
    var old = registry.upsert(environmentId, instanceId, owner, stream).toCompletableFuture();
    registry.disableUser(owner.userId());
    registry.enableUser(owner.userId());
    var fresh = registry.upsert(environmentId, instanceId, owner, next);
    acknowledge(1);

    assertThrows(CompletionException.class, old::join);
    assertTrue(registry.entries().isEmpty());
    assertEquals(2, sent.size());
    acknowledge(2);
    fresh.toCompletableFuture().join();
    registry.renewPresentEntries();
    assertEquals(3, sent.size());
    assertEquals(
        List.of(grant("", "", new byte[] {1}), next),
        sent.getLast().getGrantUpdate().getGrantsList());
  }

  @Test
  void lateDisableFailureKeepsReconfirmedGrant() throws Exception {
    registry.close();
    List<Runnable> timeouts = new ArrayList<>();
    registry =
        new DaemonGrantRegistry(Duration.ofSeconds(10), Duration.ofMinutes(10), 120, timeouts::add);
    bind();
    Grant stream = grant("file", "a".repeat(60), new byte[] {1});
    admit(stream);
    var release = new CompletableFuture<Void>();
    var entered = new CountDownLatch(1);
    // Hold result delivery, not the ordered application of ACKs.
    var held =
        registry
            .upsert(environmentId, instanceId, owner, grant("file", "b".repeat(60), new byte[] {2}))
            .thenRun(
                () -> {
                  entered.countDown();
                  release.join();
                });
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    try {
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      sent.clear();
      timeouts.clear();
      registry.disableUser(owner.userId());
      assertEquals(2, sent.size());
      timeouts.getFirst().run();
      acknowledgeAll(sent);
      assertTrue(registry.entries(environmentId, instanceId).isEmpty());
      registry.enableUser(owner.userId());
      var fresh = registry.upsert(environmentId, instanceId, owner, stream);
      acknowledge(sent.getLast().getGrantUpdate().getSequence());
      release.complete(null);
      held.toCompletableFuture().join();
      fresh.toCompletableFuture().join();
      assertEquals(2, registry.entries(environmentId, instanceId).size());
      assertTrue(
          registry
              .find(environmentId, instanceId, entry -> entry.grant().equals(stream))
              .isPresent());
    } finally {
      release.complete(null);
    }
  }

  @Test
  void disabledUserIsRemovedLocallyWhenDaemonCannotQueueRevocation() throws InterruptedException {
    bind();
    byte[] subjectKey = new byte[] {6};
    var otherOwner = new DaemonGrantRegistry.Owner(44429L, null, UUID.randomUUID());
    var other =
        registry.upsert(
            environmentId, instanceId, otherOwner, grant("exec", "other-user", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    other.toCompletableFuture().join();
    admit(grant("ide-data", "view", subjectKey));
    List<DaemonGrantRegistry.Entry> revoked = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revoked::add);
    registry.bind(environmentId, instanceId, envelope -> DaemonOfferResult.BUSY);

    registry.disableUser(owner.userId());

    List<DaemonGrantRegistry.Entry> entries = registry.entries(environmentId, instanceId);
    assertEquals(2, entries.size());
    assertTrue(
        entries.stream().anyMatch(entry -> entry.grant().getKey().getStreamType().isEmpty()));
    assertTrue(
        entries.stream()
            .anyMatch(entry -> entry.grant().getKey().getReference().equals("other-user")));
    awaitRevocations(revoked, 1);
    assertEquals(1, revoked.size());
    assertEquals("view", revoked.getFirst().grant().getKey().getReference());
  }

  @Test
  void reconcileSnapshotIncludesPendingAndDisabledAccountsWithoutExposingPendingEntries() {
    captureTimeouts();
    admit(grant("file", "committed", new byte[] {1}));
    var pendingOwner = new DaemonGrantRegistry.Owner(45772L, null, UUID.randomUUID());
    var otherEnvironment = EnvironmentId.of(9119L);
    registry.bind(otherEnvironment, instanceId, sender);
    var pending =
        registry.upsert(
            otherEnvironment, instanceId, pendingOwner, grant("exec", "pending", new byte[] {2}));
    Long disabled = 7009L;
    registry.disableUser(disabled);

    var snapshot = registry.reconcileSnapshot();
    registry.acknowledge(otherEnvironment, instanceId, sender, 1);
    pending.toCompletableFuture().join();

    assertEquals(Set.of(owner.userId(), pendingOwner.userId(), disabled), snapshot.userIds());
    assertEquals(registry.entries(environmentId, instanceId).size(), snapshot.entries().size());
    assertTrue(
        snapshot.entries().stream().allMatch(entry -> entry.environmentId().equals(environmentId)));
    assertTrue(
        registry.reconcileSnapshot().entries().stream()
            .anyMatch(entry -> entry.owner().equals(pendingOwner)));
  }

  @Test
  void batchedPresenceOnlyTouchesSelectedLiveHoldersAndCannotReviveAnEndedOwner() {
    captureTimeouts();
    var ended = grant("exec", "ended", new byte[] {1});
    admit(ended);
    var resumedOwner = new DaemonGrantRegistry.Owner(46999L, null, UUID.randomUUID());
    var resumed = grant("exec", "resumed", new byte[] {2});
    var gettingResumed = registry.upsert(environmentId, instanceId, resumedOwner, resumed);
    acknowledge(2);
    gettingResumed.toCompletableFuture().join();
    registry.setHolderPresent(resumedOwner, false);

    var otherEnvironment = EnvironmentId.of(9120L);
    registry.bind(otherEnvironment, instanceId, sender);
    var unchanged = grant("file", "unchanged", new byte[] {3});
    var unselected = new DaemonGrantRegistry.Owner(47542L, null, UUID.randomUUID());
    var admitted = registry.upsert(otherEnvironment, instanceId, unselected, unchanged);
    registry.acknowledge(otherEnvironment, instanceId, sender, 1);
    admitted.toCompletableFuture().join();
    var pendingOwner = new DaemonGrantRegistry.Owner(47839L, null, UUID.randomUUID());
    var pending =
        registry.upsert(
            otherEnvironment, instanceId, pendingOwner, grant("exec", "pending", new byte[] {4}));

    // A stale positive result races with execution cleanup whose revoke could not be queued.
    var decisions = Map.of(owner, true, resumedOwner, true, pendingOwner, false);
    registry.bind(environmentId, instanceId, envelope -> DaemonOfferResult.BUSY);
    assertThrows(
        CompletionException.class,
        () ->
            registry
                .endExecutionOwner(environmentId, instanceId, owner)
                .toCompletableFuture()
                .join());
    registry.bind(environmentId, instanceId, sender);
    registry.setHoldersPresent(decisions);
    registry.acknowledge(otherEnvironment, instanceId, sender, 2);
    pending.toCompletableFuture().join();
    assertTrue(
        registry.entries(environmentId, instanceId).stream()
            .anyMatch(entry -> entry.grant().equals(ended)));
    int beforeRenewal = sent.size();

    registry.renewPresentEntries();

    var renewed =
        sent.subList(beforeRenewal, sent.size()).stream()
            .flatMap(envelope -> envelope.getGrantUpdate().getGrantsList().stream())
            .filter(grant -> !grant.getKey().getStreamType().isEmpty())
            .toList();
    assertEquals(2, renewed.size());
    assertEquals(Set.of(resumed, unchanged), Set.copyOf(renewed));
  }

  @Test
  void unknownInstanceLifecycleOperationsAreNoOpsAndEntriesSnapshotsSpanInstances() {
    EnvironmentId absentEnvironment = EnvironmentId.of(9121L);
    String absentInstance = UUID.randomUUID().toString();
    registry.unbind(absentEnvironment, absentInstance, sender);
    registry.resend(absentEnvironment, absentInstance, sender);
    registry
        .endExecutionOwner(absentEnvironment, absentInstance, owner)
        .toCompletableFuture()
        .join();
    assertTrue(sent.isEmpty());

    bind();
    Grant first = grant("", "", new byte[32]);
    var firstUpdate = registry.upsert(environmentId, instanceId, owner, first);
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    firstUpdate.toCompletableFuture().join();

    EnvironmentId otherEnvironment = EnvironmentId.of(9122L);
    String otherInstance = UUID.randomUUID().toString();
    registry.bind(otherEnvironment, otherInstance, sender);
    byte[] otherKey = new byte[32];
    otherKey[0] = 1;
    var secondUpdate =
        registry.upsert(otherEnvironment, otherInstance, owner, grant("", "", otherKey));
    registry.acknowledge(
        otherEnvironment, otherInstance, sender, sent.getLast().getGrantUpdate().getSequence());
    secondUpdate.toCompletableFuture().join();

    assertEquals(2, registry.entries().size());
  }

  @Test
  void endingDisconnectedOwnerRemovesEntriesAndNotifiesListeners() throws InterruptedException {
    bind();
    var admitted =
        registry.upsert(environmentId, instanceId, owner, grant("file", "offline", new byte[] {4}));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    admitted.toCompletableFuture().join();
    List<DaemonGrantRegistry.Entry> revoked = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revoked::add);
    registry.unbind(environmentId, instanceId, sender);

    assertThrows(
        CompletionException.class,
        () ->
            registry
                .endExecutionOwner(environmentId, instanceId, owner)
                .toCompletableFuture()
                .join());
    awaitRevocations(revoked, 2);
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());

    DaemonGrantRegistry.Owner unused =
        new DaemonGrantRegistry.Owner(51546L, new UUID(0, 7001), UUID.randomUUID());
    registry.endExecutionOwner(environmentId, instanceId, unused).toCompletableFuture().join();
  }

  @Test
  void revokeBeforeAckQueuesRevocationAndNeverRetainsOrRenewsPendingGrant()
      throws ReflectiveOperationException, InterruptedException {
    captureTimeouts();
    byte[] subjectKey = {1};
    Grant pending = grant("file", "pending", subjectKey);
    var admitted = registry.upsert(environmentId, instanceId, owner, pending).toCompletableFuture();
    long upsertSequence = sent.getFirst().getGrantUpdate().getSequence();
    List<DaemonGrantRegistry.Entry> revokedEntries = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(revokedEntries::add);

    var revoked =
        registry.revoke(
            environmentId,
            instanceId,
            entry -> entry.grant().getKey().getReference().equals("pending"));

    assertEquals(2, sent.size());
    GrantUpdate revocation = sent.getLast().getGrantUpdate();
    assertTrue(revocation.getSequence() > upsertSequence);
    assertEquals(
        List.of(pending.getKey(), grant("", "", subjectKey).getKey()), revocation.getRevokedList());

    acknowledge(upsertSequence);
    admitted.join();
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    assertTrue(presentOwners().isEmpty());
    int beforeRenewal = sent.size();
    registry.renewPresentEntries();
    assertEquals(beforeRenewal, sent.size());

    acknowledge(revocation.getSequence());
    revoked.toCompletableFuture().join();
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    awaitRevocations(revokedEntries, 2);
    assertEquals(2, revokedEntries.size());
  }

  @Test
  void revokeBeforeAckKeepsConnectionGrantUsedByLiveStream() {
    captureTimeouts();
    byte[] subjectKey = {1};
    Grant live = grant("exec", "live", subjectKey);
    admit(live);
    Grant pending = grant("file", "pending", subjectKey);
    var admitted = registry.upsert(environmentId, instanceId, owner, pending).toCompletableFuture();
    long pendingSequence = sent.getLast().getGrantUpdate().getSequence();
    assertEquals(1, sent.getLast().getGrantUpdate().getGrantsCount());

    var revoked =
        registry.revoke(
            environmentId,
            instanceId,
            entry -> entry.grant().getKey().getReference().equals("pending"));

    GrantUpdate revocation = sent.getLast().getGrantUpdate();
    assertEquals(1, revocation.getRevokedCount());
    assertEquals(pending.getKey(), revocation.getRevoked(0));

    acknowledge(pendingSequence);
    admitted.join();
    List<DaemonGrantRegistry.Entry> entries = registry.entries(environmentId, instanceId);
    assertEquals(2, entries.size());
    assertTrue(entries.stream().anyMatch(entry -> entry.grant().equals(live)));
    assertTrue(
        entries.stream().anyMatch(entry -> entry.grant().getKey().getStreamType().isEmpty()));

    int beforeRenewal = sent.size();
    registry.renewPresentEntries();
    assertEquals(beforeRenewal + 1, sent.size());
    GrantUpdate renewal = sent.getLast().getGrantUpdate();
    assertEquals(2, renewal.getGrantsCount());
    assertEquals(Set.of(grant("", "", subjectKey), live), Set.copyOf(renewal.getGrantsList()));

    acknowledge(revocation.getSequence());
    revoked.toCompletableFuture().join();
    acknowledge(renewal.getSequence());
    assertEquals(2, registry.entries(environmentId, instanceId).size());
  }

  // 确认必须释放实例锁，其他线程随后仍能签发、读取和撤销。
  @Test
  void acknowledgementReleasesTheInstanceLockForOtherThreads() throws Exception {
    captureTimeouts();
    admit(grant("exec", "first", new byte[] {1}));

    var other =
        new FutureTask<>(
            () -> {
              registry.upsert(
                  environmentId, instanceId, owner, grant("exec", "next", new byte[] {2}));
              int entries = registry.entries(environmentId, instanceId).size();
              registry.revoke(environmentId, instanceId, entry -> true);
              return entries;
            });
    Thread thread = new Thread(other);
    thread.setDaemon(true);
    thread.start();

    assertEquals(2, other.get(5, TimeUnit.SECONDS));
    assertEquals(3, sent.size());
  }

  // nanoTime 期限溢出为负数时仍按时间差判断。
  @Test
  void deadlinesAreComparedByDifferenceAcrossNanoTimeOverflow() {
    long now = Long.MAX_VALUE - 5;
    long deadline = now + 10;

    assertTrue(deadline < 0);
    assertFalse(DaemonGrantRegistry.deadlinePassed(now, deadline));
    assertFalse(DaemonGrantRegistry.deadlinePassed(deadline - 1, deadline));
    assertTrue(DaemonGrantRegistry.deadlinePassed(deadline, deadline));
    assertTrue(DaemonGrantRegistry.deadlinePassed(deadline + 1, deadline));
  }

  @Test
  void revokeRetainsConnectionGrantWhileAnotherStreamForSubjectIsPending() {
    bind();
    byte[] subjectKey = new byte[32];
    var first =
        registry.upsert(environmentId, instanceId, owner, grant("file", "first", subjectKey));
    acknowledge(sent.getFirst().getGrantUpdate().getSequence());
    first.toCompletableFuture().join();
    var second =
        registry.upsert(environmentId, instanceId, owner, grant("exec", "second", subjectKey));
    long secondSequence = sent.getLast().getGrantUpdate().getSequence();

    var revoked =
        registry.revoke(
            environmentId,
            instanceId,
            entry -> entry.grant().getKey().getReference().equals("first"));
    GrantUpdate revokeUpdate = sent.getLast().getGrantUpdate();
    assertEquals(1, revokeUpdate.getRevokedCount());
    assertEquals("first", revokeUpdate.getRevoked(0).getReference());

    acknowledge(secondSequence);
    acknowledge(revokeUpdate.getSequence());
    second.toCompletableFuture().join();
    revoked.toCompletableFuture().join();
    assertEquals(2, registry.entries(environmentId, instanceId).size());
  }

  @Test
  void disconnectedEndRetainsConnectionUntilLastOwnerAndNotifiesAfterLocalRemoval()
      throws InterruptedException {
    bind();
    byte[] subjectKey = new byte[32];
    var firstOwner =
        new DaemonGrantRegistry.Owner(owner.userId(), owner.loginSessionId(), UUID.randomUUID());
    var lastUpsertOwner =
        new DaemonGrantRegistry.Owner(owner.userId(), owner.loginSessionId(), UUID.randomUUID());
    var first =
        registry.upsert(
            environmentId, instanceId, firstOwner, grant("file", "first-holder", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    first.toCompletableFuture().join();
    var lastUpsert =
        registry.upsert(
            environmentId, instanceId, lastUpsertOwner, grant("exec", "last-upsert", subjectKey));
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    lastUpsert.toCompletableFuture().join();
    registry.unbind(environmentId, instanceId, sender);

    List<DaemonGrantRegistry.Entry> revoked = new CopyOnWriteArrayList<>();
    List<List<DaemonGrantRegistry.Entry>> statesAtNotification = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(
        entry -> {
          statesAtNotification.add(registry.entries(environmentId, instanceId));
          revoked.add(entry);
        });

    assertThrows(
        CompletionException.class,
        () ->
            registry
                .endExecutionOwner(environmentId, instanceId, lastUpsertOwner)
                .toCompletableFuture()
                .join());
    awaitRevocations(revoked, 1);
    assertEquals(1, revoked.size());
    assertEquals("last-upsert", revoked.getFirst().grant().getKey().getReference());
    assertEquals(2, statesAtNotification.getFirst().size());
    assertTrue(
        statesAtNotification.getFirst().stream()
            .anyMatch(entry -> entry.grant().getKey().getStreamType().isEmpty()));
    assertTrue(
        statesAtNotification.getFirst().stream()
            .anyMatch(entry -> entry.grant().getKey().getReference().equals("first-holder")));

    assertThrows(
        CompletionException.class,
        () ->
            registry
                .endExecutionOwner(environmentId, instanceId, firstOwner)
                .toCompletableFuture()
                .join());
    awaitRevocations(revoked, 3);
    assertEquals(3, revoked.size());
    assertTrue(registry.entries(environmentId, instanceId).isEmpty());
    assertTrue(statesAtNotification.subList(1, 3).stream().allMatch(List::isEmpty));
  }

  @Test
  void failedQueueingDoesNotLeavePendingGrants() {
    EnvironmentId unboundEnvironment = EnvironmentId.of(9123L);
    String unboundInstance = UUID.randomUUID().toString();
    registry.bind(unboundEnvironment, unboundInstance, envelope -> DaemonOfferResult.BUSY);
    var busy =
        registry.upsert(
            unboundEnvironment, unboundInstance, owner, grant("file", "busy", new byte[] {4}));
    assertThrows(CompletionException.class, () -> busy.toCompletableFuture().join());
    assertTrue(registry.entries(unboundEnvironment, unboundInstance).isEmpty());

    EnvironmentId throwingEnvironment = EnvironmentId.of(9124L);
    String throwingInstance = UUID.randomUUID().toString();
    registry.bind(
        throwingEnvironment,
        throwingInstance,
        envelope -> {
          throw new IllegalStateException("send failed");
        });
    var failed =
        registry.upsert(
            throwingEnvironment, throwingInstance, owner, grant("file", "throws", new byte[] {5}));
    assertThrows(CompletionException.class, () -> failed.toCompletableFuture().join());
    assertTrue(registry.entries(throwingEnvironment, throwingInstance).isEmpty());
  }

  @Test
  void scheduledRenewalContinuesAfterRuntimeExceptionAndIsolatesOtherInstances() throws Exception {
    registry.close();
    AtomicInteger timeoutCalls = new AtomicInteger();
    CountDownLatch secondRenewalSent = new CountDownLatch(1);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      registry =
          new DaemonGrantRegistry(
              Duration.ofSeconds(10),
              Duration.ofMinutes(10),
              Duration.ofMillis(10),
              4096,
              task -> {
                int call = timeoutCalls.incrementAndGet();
                if (call == 2) {
                  throw new IllegalStateException("transient renewal scheduling failure");
                }
                if (call >= 3) {
                  secondRenewalSent.countDown();
                }
              },
              scheduler);
      bind();
      admit(grant("exec", "run-recover", new byte[] {1}));

      assertTrue(
          secondRenewalSent.await(2, TimeUnit.SECONDS),
          "periodic renewal stopped after a single RuntimeException");
    } finally {
      registry.close();
      scheduler.shutdownNow();
    }
  }

  @Test
  void renewalFailureOnOneInstanceDoesNotSkipRemainingInstancesInSameTick() {
    registry.close();
    AtomicInteger timeoutCalls = new AtomicInteger();
    registry =
        new DaemonGrantRegistry(
            Duration.ofSeconds(10),
            Duration.ofMinutes(10),
            4096,
            task -> {
              if (timeoutCalls.incrementAndGet() == 3) {
                throw new IllegalStateException("first instance renewal failure");
              }
            });
    EnvironmentId secondEnvironment = EnvironmentId.of(9125L);
    String secondInstance = UUID.randomUUID().toString();
    List<Envelope> secondSent = new CopyOnWriteArrayList<>();
    DaemonGrantRegistry.Sender secondSender =
        envelope -> {
          secondSent.add(envelope);
          return DaemonOfferResult.ACCEPTED;
        };
    bind();
    admit(grant("exec", "first-instance", new byte[] {1}));
    registry.bind(secondEnvironment, secondInstance, secondSender);
    var admitted =
        registry.upsert(
            secondEnvironment,
            secondInstance,
            owner,
            grant("exec", "second-instance", new byte[] {2}));
    registry.acknowledge(
        secondEnvironment,
        secondInstance,
        secondSender,
        secondSent.getFirst().getGrantUpdate().getSequence());
    admitted.toCompletableFuture().join();
    sent.clear();
    secondSent.clear();

    registry.renewPresentEntries();

    assertEquals(1, sent.size());
    assertEquals(1, secondSent.size());
  }

  @Test
  void renewalDoesNotSwallowJvmError() {
    registry.close();
    AtomicInteger timeoutCalls = new AtomicInteger();
    registry =
        new DaemonGrantRegistry(
            Duration.ofSeconds(10),
            Duration.ofMinutes(10),
            4096,
            task -> {
              if (timeoutCalls.incrementAndGet() == 2) {
                throw new AssertionError("fatal jvm error");
              }
            });
    bind();
    admit(grant("exec", "run-error", new byte[] {2}));

    assertThrows(AssertionError.class, registry::renewPresentEntries);
  }

  @Test
  void revocationListenerRuntimeExceptionDoesNotBlockRemainingListenersOrEntries()
      throws InterruptedException {
    bind();
    admit(grant("file", "isolated-revocation", new byte[] {3}));
    List<DaemonGrantRegistry.Entry> failingSeen = new CopyOnWriteArrayList<>();
    List<DaemonGrantRegistry.Entry> healthySeen = new CopyOnWriteArrayList<>();
    registry.addRevocationListener(
        entry -> {
          failingSeen.add(entry);
          throw new IllegalStateException("listener failed");
        });
    registry.addRevocationListener(healthySeen::add);

    var revoked = registry.revoke(environmentId, instanceId, entry -> true);
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    revoked.toCompletableFuture().join();

    awaitRevocations(healthySeen, 2);
    assertEquals(2, healthySeen.size());
    assertEquals(2, failingSeen.size());
  }

  @Test
  void revocationListenerDoesNotSwallowJvmError() {
    AtomicBoolean secondCalled = new AtomicBoolean();
    registry.addRevocationListener(
        entry -> {
          throw new AssertionError("fatal listener error");
        });
    registry.addRevocationListener(entry -> secondCalled.set(true));
    var entry =
        new DaemonGrantRegistry.Entry(
            environmentId, instanceId, owner, grant("file", "fatal-listener", new byte[] {4}));

    assertThrows(AssertionError.class, () -> registry.dispatchRevocations(List.of(entry)));
    assertFalse(secondCalled.get());
  }

  private void assertAggregateGrantsAreBatched(List<Envelope> envelopes, int expectedGrants) {
    assertTrue(envelopes.size() > 1);
    int grantCount = 0;
    boolean pairedConnectionAndStream = false;
    long previousSequence = 0;
    for (Envelope envelope : envelopes) {
      assertTrue(envelope.getSerializedSize() <= 16 * 1024 * 1024);
      ControlProtocolCodec.encodeBinary(envelope);
      GrantUpdate update = envelope.getGrantUpdate();
      assertTrue(update.getSequence() > previousSequence);
      previousSequence = update.getSequence();
      grantCount += update.getGrantsCount();
      boolean hasConnection =
          update.getGrantsList().stream()
              .anyMatch(grant -> grant.getKey().getStreamType().isEmpty());
      boolean hasStream =
          update.getGrantsList().stream()
              .anyMatch(grant -> !grant.getKey().getStreamType().isEmpty());
      pairedConnectionAndStream |= hasConnection && hasStream;
    }
    assertEquals(expectedGrants, grantCount);
    assertTrue(pairedConnectionAndStream);
  }

  private void acknowledgeAll(List<Envelope> envelopes) {
    long previousSequence = 0;
    for (Envelope envelope : envelopes) {
      long sequence = envelope.getGrantUpdate().getSequence();
      assertTrue(sequence > previousSequence);
      previousSequence = sequence;
      acknowledge(sequence);
    }
  }

  private int instanceStateCount() throws ReflectiveOperationException {
    return instances().size();
  }

  private Map<?, ?> instances() throws ReflectiveOperationException {
    Field instances = DaemonGrantRegistry.class.getDeclaredField("instances");
    instances.setAccessible(true);
    return (Map<?, ?>) instances.get(registry);
  }

  private List<Object> presentOwners() throws ReflectiveOperationException {
    List<Object> owners = new ArrayList<>();
    for (Object state : instances().values()) {
      Field present = state.getClass().getDeclaredField("presentOwners");
      present.setAccessible(true);
      owners.addAll((Set<?>) present.get(state));
    }
    return owners;
  }

  private void useTimeouts(Duration acknowledgement, Duration lease) {
    registry.close();
    registry = new DaemonGrantRegistry(acknowledgement, lease);
    bind();
  }

  private void bind() {
    registry.bind(environmentId, instanceId, sender);
  }

  private void admit(Grant grant) {
    var result = registry.upsert(environmentId, instanceId, owner, grant);
    acknowledge(sent.getLast().getGrantUpdate().getSequence());
    result.toCompletableFuture().join();
  }

  private void awaitSentCount(int count) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (sent.size() < count && System.nanoTime() < deadline) {
      Thread.sleep(2);
    }
    assertTrue(sent.size() >= count, "grant registry did not send the compensation update");
  }

  private void awaitNoEntries() throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!registry.entries(environmentId, instanceId).isEmpty()) {
      assertTrue(System.nanoTime() < deadline, "grant entries did not lapse");
      Thread.sleep(10);
    }
  }

  private static void awaitRevocations(List<DaemonGrantRegistry.Entry> entries, int count)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (entries.size() < count && System.nanoTime() < deadline) {
      Thread.sleep(2);
    }
  }

  private void acknowledge(long sequence) {
    registry.acknowledge(environmentId, instanceId, sender, sequence);
  }

  private static Grant grant(String type, String reference, byte[] subjectKey) {
    return Grant.newBuilder()
        .setKey(
            GrantKey.newBuilder()
                .setSubjectKey(ByteString.copyFrom(subjectKey))
                .setStreamType(type)
                .setReference(reference))
        .build();
  }
}
