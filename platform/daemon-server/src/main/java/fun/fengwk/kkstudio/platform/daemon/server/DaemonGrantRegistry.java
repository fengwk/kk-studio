package fun.fengwk.kkstudio.platform.daemon.server;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantUpdate;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Per-Daemon-instance grant state and acknowledgement coordination for the control protocol. */
public final class DaemonGrantRegistry implements AutoCloseable {

  public static final Duration ACK_TIMEOUT = Duration.ofSeconds(10);
  public static final Duration RENEWAL_INTERVAL = Duration.ofSeconds(60);
  private static final Duration GRANT_LEASE = Duration.ofMinutes(10);

  public record Owner(UUID userId, UUID loginSessionId, UUID holderId) {
    public Owner {
      Objects.requireNonNull(holderId, "holderId");
    }
  }

  public record Entry(
      EnvironmentId environmentId, String daemonInstanceId, Owner owner, Grant grant) {}

  @FunctionalInterface
  interface Sender {
    DaemonOfferResult send(Envelope envelope);
  }

  private record InstanceKey(EnvironmentId environmentId, String daemonInstanceId) {}

  private static final class Pending {
    private final CompletableFuture<Void> result = new CompletableFuture<>();
    private final List<Entry> added;
    private final List<Entry> removed;
    private final boolean revokeOnTimeout;
    private boolean timedOut;
    private boolean revocationNotified;

    private Pending(List<Entry> added, List<Entry> removed, boolean revokeOnTimeout) {
      this.added = List.copyOf(added);
      this.removed = List.copyOf(removed);
      this.revokeOnTimeout = revokeOnTimeout;
    }
  }

  private static final class InstanceState {
    private Sender sender;
    private long sequence;
    private final Map<GrantKey, Entry> entries = new HashMap<>();
    private final Map<GrantKey, Long> expiresAtNanos = new HashMap<>();
    private final Set<Owner> presentOwners = ConcurrentHashMap.newKeySet();
    private final Map<Owner, Long> endedOwners = new HashMap<>();
    private final Map<Long, Pending> pending = new HashMap<>();

    private InstanceState(Sender sender) {
      this.sender = sender;
    }
  }

  private static final ScheduledExecutorService TIMER =
      Executors.newSingleThreadScheduledExecutor(
          task -> {
            Thread thread = new Thread(task, "daemon-grant-renewal");
            thread.setDaemon(true);
            return thread;
          });

  private static final ExecutorService REVOCATION_CALLBACKS =
      Executors.newSingleThreadExecutor(
          task -> {
            Thread thread = new Thread(task, "daemon-grant-revocations");
            thread.setDaemon(true);
            return thread;
          });

  private final Map<InstanceKey, InstanceState> instances = new ConcurrentHashMap<>();
  private final Set<UUID> disabledUsers = ConcurrentHashMap.newKeySet();
  private final List<Consumer<Entry>> revocationListeners = new CopyOnWriteArrayList<>();
  private final Duration ackTimeout;
  private final Duration grantLease;
  private final int aggregateMessageLimit;
  private final ScheduledFuture<?> renewalTask;

  public DaemonGrantRegistry() {
    this(ACK_TIMEOUT);
  }

  DaemonGrantRegistry(Duration ackTimeout) {
    this(ackTimeout, GRANT_LEASE);
  }

  DaemonGrantRegistry(Duration ackTimeout, Duration grantLease) {
    this(ackTimeout, grantLease, ControlFraming.MAX_MESSAGE_BYTES);
  }

  DaemonGrantRegistry(Duration ackTimeout, Duration grantLease, int aggregateMessageLimit) {
    this.ackTimeout = Objects.requireNonNull(ackTimeout, "ackTimeout");
    this.grantLease = Objects.requireNonNull(grantLease, "grantLease");
    if (aggregateMessageLimit < 1 || aggregateMessageLimit > ControlFraming.MAX_MESSAGE_BYTES) {
      throw new IllegalArgumentException("invalid aggregate grant update limit");
    }
    this.aggregateMessageLimit = aggregateMessageLimit;
    renewalTask =
        TIMER.scheduleAtFixedRate(
            this::renewPresentEntries,
            RENEWAL_INTERVAL.toMillis(),
            RENEWAL_INTERVAL.toMillis(),
            TimeUnit.MILLISECONDS);
  }

  void bind(EnvironmentId environmentId, String daemonInstanceId, Sender sender) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(sender, "sender");
    InstanceKey key = new InstanceKey(environmentId, daemonInstanceId);
    List<Pending> failed = new ArrayList<>();
    instances.compute(
        key,
        (ignored, existing) -> {
          InstanceState state = existing == null ? new InstanceState(sender) : existing;
          synchronized (state) {
            state.sender = sender;
            state.sequence = 0;
            detachPending(state, failed);
          }
          return state;
        });
    failPending(failed, new IllegalStateException("control connection replaced"));
  }

  void unbind(EnvironmentId environmentId, String daemonInstanceId, Sender sender) {
    InstanceKey key = new InstanceKey(environmentId, daemonInstanceId);
    List<Pending> failed = new ArrayList<>();
    instances.computeIfPresent(
        key,
        (ignored, state) -> {
          synchronized (state) {
            if (state.sender == sender) {
              state.sender = null;
              detachPending(state, failed);
            }
            pruneExpired(state);
            if (isIdleUnbound(state)) {
              state.presentOwners.clear();
              return null;
            }
            return state;
          }
        });
    failPending(failed, new IllegalStateException("control connection closed"));
  }

  /** Upsert a grant; completion means that the Daemon applied and acknowledged the update. */
  public CompletionStage<Void> upsert(
      EnvironmentId environmentId, String daemonInstanceId, Owner owner, Grant grant) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(grant, "grant");
    InstanceState state = requireBound(environmentId, daemonInstanceId);
    synchronized (state) {
      if (disabledUsers.contains(owner.userId())) {
        return CompletableFuture.failedFuture(new IllegalStateException("grant owner is disabled"));
      }
      pruneExpired(state);
      if (state.endedOwners.containsKey(owner)) {
        return CompletableFuture.failedFuture(new IllegalStateException("grant holder has ended"));
      }
      Entry previous = state.entries.get(grant.getKey());
      if (previous != null && previous.grant().equals(grant) && previous.owner().equals(owner)) {
        state.presentOwners.add(owner);
        return CompletableFuture.completedFuture(null);
      }
      List<Entry> added = new ArrayList<>();
      added.add(new Entry(environmentId, daemonInstanceId, owner, grant));
      GrantUpdate.Builder update = GrantUpdate.newBuilder().addGrants(grant);
      if (!grant.getKey().getStreamType().isEmpty()) {
        GrantKey connectionKey =
            GrantKey.newBuilder().setSubjectKey(grant.getKey().getSubjectKey()).build();
        Entry connectionEntry = state.entries.get(connectionKey);
        if (connectionEntry == null || !connectionEntry.owner().equals(owner)) {
          Grant connectionGrant = Grant.newBuilder().setKey(connectionKey).build();
          added.add(new Entry(environmentId, daemonInstanceId, owner, connectionGrant));
          update.addGrants(connectionGrant);
        }
      }
      return send(state, environmentId, update.build(), added, List.of(), true);
    }
  }

  /** Register a hook for relay/session cleanup after a revoked grant is applied by its Daemon. */
  public void addRevocationListener(Consumer<Entry> listener) {
    revocationListeners.add(Objects.requireNonNull(listener, "listener"));
  }

  /** Finalize one execution holder so pending or future upserts cannot restore its grants. */
  public CompletionStage<Void> endExecutionOwner(
      EnvironmentId environmentId, String daemonInstanceId, Owner owner) {
    Objects.requireNonNull(owner, "owner");
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return CompletableFuture.completedFuture(null);
    }
    synchronized (state) {
      state.endedOwners.put(owner, System.nanoTime() + grantLease.toNanos());
      state.presentOwners.remove(owner);
      if (state.sender == null) {
        List<Entry> removed =
            state.entries.values().stream().filter(entry -> entry.owner().equals(owner)).toList();
        removed.forEach(
            entry -> {
              state.entries.remove(entry.grant().getKey());
              state.expiresAtNanos.remove(entry.grant().getKey());
            });
        if (!removed.isEmpty()) {
          notifyRevocationListeners(removed);
          return CompletableFuture.failedFuture(
              new IllegalStateException("Daemon disconnected; grants will lapse"));
        }
        return CompletableFuture.completedFuture(null);
      }
      return revoke(environmentId, daemonInstanceId, entry -> entry.owner().equals(owner));
    }
  }

  /** Revoke all entries matching a predicate and wait asynchronously for application. */
  public CompletionStage<Void> revoke(
      EnvironmentId environmentId, String daemonInstanceId, Predicate<Entry> predicate) {
    Objects.requireNonNull(predicate, "predicate");
    InstanceState state = requireBound(environmentId, daemonInstanceId);
    synchronized (state) {
      pruneExpired(state);
      return revokeLocked(environmentId, daemonInstanceId, state, predicate);
    }
  }

  /** Prevent future grants and revoke every current grant owned by a disabled account. */
  public void disableUser(UUID userId) {
    Objects.requireNonNull(userId, "userId");
    disabledUsers.add(userId);
    instances.forEach(
        (key, state) -> {
          synchronized (state) {
            pruneExpired(state);
            revokeLocked(
                    key.environmentId(),
                    key.daemonInstanceId(),
                    state,
                    entry -> userId.equals(entry.owner().userId()))
                .whenComplete(
                    (ignored, failure) -> {
                      if (failure != null) {
                        forgetUserEntries(state, userId);
                      }
                    });
          }
        });
  }

  /** Allow new grants after the account is explicitly enabled again. */
  public void enableUser(UUID userId) {
    disabledUsers.remove(Objects.requireNonNull(userId, "userId"));
  }

  private void forgetUserEntries(InstanceState state, UUID userId) {
    synchronized (state) {
      List<Entry> removed =
          new ArrayList<>(
              state.entries.values().stream()
                  .filter(entry -> userId.equals(entry.owner().userId()))
                  .toList());
      Set<GrantKey> removedKeys = new HashSet<>();
      removed.forEach(entry -> removedKeys.add(entry.grant().getKey()));
      for (Entry entry : List.copyOf(removed)) {
        if (entry.grant().getKey().getStreamType().isEmpty()) {
          continue;
        }
        byte[] subjectKey = entry.grant().getKey().getSubjectKey().toByteArray();
        boolean otherStream =
            state.entries.values().stream()
                    .anyMatch(
                        candidate ->
                            !candidate.grant().getKey().getStreamType().isEmpty()
                                && Arrays.equals(
                                    candidate.grant().getKey().getSubjectKey().toByteArray(),
                                    subjectKey)
                                && !removedKeys.contains(candidate.grant().getKey()))
                || state.pending.values().stream()
                    .filter(candidate -> !candidate.timedOut)
                    .flatMap(candidate -> candidate.added.stream())
                    .anyMatch(
                        candidate ->
                            !candidate.grant().getKey().getStreamType().isEmpty()
                                && Arrays.equals(
                                    candidate.grant().getKey().getSubjectKey().toByteArray(),
                                    subjectKey)
                                && !userId.equals(candidate.owner().userId()));
        if (!otherStream) {
          GrantKey connectionKey =
              GrantKey.newBuilder().setSubjectKey(entry.grant().getKey().getSubjectKey()).build();
          Entry connection = state.entries.get(connectionKey);
          if (connection != null && removedKeys.add(connection.grant().getKey())) {
            removed.add(connection);
          }
        }
      }
      removed.forEach(
          entry -> {
            state.entries.remove(entry.grant().getKey());
            state.expiresAtNanos.remove(entry.grant().getKey());
          });
      state.presentOwners.removeIf(
          owner ->
              state.entries.values().stream()
                  .noneMatch(
                      entry ->
                          entry.owner().equals(owner)
                              && !entry.grant().getKey().getStreamType().isEmpty()));
      if (!removed.isEmpty()) {
        notifyRevocationListeners(removed);
      }
    }
  }

  private CompletionStage<Void> revokeLocked(
      EnvironmentId environmentId,
      String daemonInstanceId,
      InstanceState state,
      Predicate<Entry> predicate) {
    List<Entry> removed =
        new ArrayList<>(state.entries.values().stream().filter(predicate).toList());
    Set<GrantKey> removedKeys = new HashSet<>();
    removed.forEach(entry -> removedKeys.add(entry.grant().getKey()));
    for (Entry entry : List.copyOf(removed)) {
      if (!entry.grant().getKey().getStreamType().isEmpty()) {
        byte[] subjectKey = entry.grant().getKey().getSubjectKey().toByteArray();
        boolean hasOtherStream =
            state.entries.values().stream()
                    .anyMatch(
                        candidate ->
                            !candidate.grant().getKey().getStreamType().isEmpty()
                                && Arrays.equals(
                                    candidate.grant().getKey().getSubjectKey().toByteArray(),
                                    subjectKey)
                                && !removedKeys.contains(candidate.grant().getKey()))
                || state.pending.values().stream()
                    .filter(candidate -> !candidate.timedOut)
                    .flatMap(candidate -> candidate.added.stream())
                    .anyMatch(
                        candidate ->
                            !candidate.grant().getKey().getStreamType().isEmpty()
                                && Arrays.equals(
                                    candidate.grant().getKey().getSubjectKey().toByteArray(),
                                    subjectKey)
                                && !predicate.test(candidate));
        if (!hasOtherStream) {
          GrantKey connectionKey =
              GrantKey.newBuilder().setSubjectKey(entry.grant().getKey().getSubjectKey()).build();
          Entry connection = state.entries.get(connectionKey);
          if (connection != null && removedKeys.add(connection.grant().getKey())) {
            removed.add(connection);
          }
        }
      }
    }
    if (removed.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    if (state.sender == null) {
      removed.forEach(
          entry -> {
            state.entries.remove(entry.grant().getKey());
            state.expiresAtNanos.remove(entry.grant().getKey());
          });
      state.presentOwners.removeIf(
          owner ->
              state.entries.values().stream()
                  .noneMatch(
                      entry ->
                          entry.owner().equals(owner)
                              && !entry.grant().getKey().getStreamType().isEmpty()));
      notifyRevocationListeners(removed);
      return CompletableFuture.completedFuture(null);
    }
    return sendAggregate(state, environmentId, removed, false);
  }

  public Optional<Entry> find(
      EnvironmentId environmentId, String daemonInstanceId, Predicate<Entry> predicate) {
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return Optional.empty();
    }
    synchronized (state) {
      pruneExpired(state);
      return state.entries.values().stream().filter(predicate).findFirst();
    }
  }

  public boolean admitsUser(EnvironmentId environmentId, String daemonInstanceId, UUID userId) {
    return find(
            environmentId,
            daemonInstanceId,
            entry ->
                entry.grant().getKey().getStreamType().isEmpty()
                    && userId.equals(entry.owner().userId()))
        .isPresent();
  }

  public boolean admitsStaticKey(
      EnvironmentId environmentId, String daemonInstanceId, byte[] staticKey) {
    Objects.requireNonNull(staticKey, "staticKey");
    return find(
            environmentId,
            daemonInstanceId,
            entry ->
                entry.grant().getKey().getStreamType().isEmpty()
                    && Arrays.equals(
                        entry.grant().getKey().getSubjectKey().toByteArray(), staticKey))
        .isPresent();
  }

  /** Mark a holder absent to stop renewal; its last acknowledged lease then lapses naturally. */
  public void setHolderPresent(Owner owner, boolean present) {
    Objects.requireNonNull(owner, "owner");
    instances
        .values()
        .forEach(
            state -> {
              synchronized (state) {
                if (present) {
                  state.presentOwners.add(owner);
                } else {
                  state.presentOwners.remove(owner);
                }
              }
            });
  }

  void resend(EnvironmentId environmentId, String daemonInstanceId, Sender sender) {
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return;
    }
    synchronized (state) {
      if (state.sender != sender) {
        return;
      }
      pruneExpired(state);
      List<Entry> snapshot =
          state.entries.values().stream().filter(entry -> isHolderPresent(state, entry)).toList();
      if (!snapshot.isEmpty()) {
        sendAggregate(state, environmentId, snapshot, true);
      }
    }
  }

  public List<Entry> entries() {
    List<Entry> snapshot = new ArrayList<>();
    instances.forEach(
        (key, state) -> {
          synchronized (state) {
            pruneExpired(state);
            snapshot.addAll(state.entries.values());
          }
        });
    return List.copyOf(snapshot);
  }

  /** Account IDs represented by current, pending, or disabled grant state for hint resync. */
  public Set<UUID> trackedUserIds() {
    Set<UUID> userIds = ConcurrentHashMap.newKeySet();
    userIds.addAll(disabledUsers);
    instances.forEach(
        (key, state) -> {
          synchronized (state) {
            pruneExpired(state);
            state.entries.values().forEach(entry -> userIds.add(entry.owner().userId()));
            state.pending.values().stream()
                .flatMap(pending -> pending.added.stream())
                .forEach(entry -> userIds.add(entry.owner().userId()));
          }
        });
    return Set.copyOf(userIds);
  }

  public List<Entry> entries(EnvironmentId environmentId, String daemonInstanceId) {
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return List.of();
    }
    synchronized (state) {
      pruneExpired(state);
      return List.copyOf(state.entries.values());
    }
  }

  /** Called by the bound control session for each GRANT_ACK. */
  void acknowledge(EnvironmentId environmentId, String daemonInstanceId, long sequence) {
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      throw new IllegalStateException("grant acknowledgement has no registered daemon");
    }
    Pending pending;
    boolean notifyRevocation;
    List<Entry> invalidatedAdditions;
    synchronized (state) {
      long nextSequence =
          state.pending.keySet().stream().mapToLong(Long::longValue).min().orElse(0);
      if (sequence <= 0 || sequence != nextSequence) {
        throw new IllegalStateException("unexpected grant acknowledgement sequence");
      }
      pending = state.pending.remove(sequence);
      if (pending == null) {
        throw new IllegalStateException("unexpected grant acknowledgement sequence");
      }
      pending.removed.forEach(
          entry -> {
            state.entries.remove(entry.grant().getKey());
            state.expiresAtNanos.remove(entry.grant().getKey());
          });
      invalidatedAdditions =
          pending.added.stream()
              .filter(
                  entry ->
                      state.endedOwners.containsKey(entry.owner())
                          || disabledUsers.contains(entry.owner().userId()))
              .toList();
      if (!pending.timedOut || !pending.revokeOnTimeout) {
        long expiresAt = System.nanoTime() + grantLease.toNanos();
        pending.added.stream()
            .filter(
                entry ->
                    !state.endedOwners.containsKey(entry.owner())
                        && !disabledUsers.contains(entry.owner().userId()))
            .forEach(
                entry -> {
                  state.entries.put(entry.grant().getKey(), entry);
                  state.expiresAtNanos.put(entry.grant().getKey(), expiresAt);
                  state.presentOwners.add(entry.owner());
                });
      }
      if (!invalidatedAdditions.isEmpty()) {
        List<Entry> compensation =
            invalidatedAdditions.stream()
                .filter(entry -> !isRetainedConnectionGrant(state, pending, entry))
                .toList();
        GrantUpdate.Builder revoke = GrantUpdate.newBuilder();
        compensation.forEach(entry -> revoke.addRevoked(entry.grant().getKey()));
        send(state, environmentId, revoke.build(), List.of(), compensation, false);
      }
      notifyRevocation = !pending.revocationNotified && !pending.removed.isEmpty();
      pending.revocationNotified = true;
    }
    TIMER.execute(
        () -> {
          if (invalidatedAdditions.isEmpty()) {
            pending.result.complete(null);
          } else {
            pending.result.completeExceptionally(
                new IllegalStateException("grant owner was invalidated"));
          }
        });
    if (notifyRevocation) {
      notifyRevocationListeners(pending.removed);
    }
  }

  private CompletionStage<Void> send(
      InstanceState state,
      EnvironmentId environmentId,
      GrantUpdate update,
      List<Entry> added,
      List<Entry> removed,
      boolean revokeOnTimeout) {
    long sequence = ++state.sequence;
    GrantUpdate sequenced = update.toBuilder().setSequence(sequence).build();
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_UPDATE)
            .setEnvironmentId(environmentId.value().toString())
            .setGrantUpdate(sequenced)
            .build();
    int size = envelope.getSerializedSize();
    if (size <= 0 || size > ControlFraming.MAX_MESSAGE_BYTES) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("grant update exceeds control message limit"));
    }
    Pending pending = new Pending(added, removed, revokeOnTimeout);
    state.pending.put(sequence, pending);
    try {
      if (state.sender == null || state.sender.send(envelope) != DaemonOfferResult.ACCEPTED) {
        state.pending.remove(sequence);
        pending.result.completeExceptionally(
            new IllegalStateException("grant update could not be queued"));
        return pending.result;
      }
    } catch (RuntimeException error) {
      state.pending.remove(sequence);
      pending.result.completeExceptionally(error);
      return pending.result;
    }
    TIMER.schedule(
        () -> timeout(state, environmentId, sequence),
        ackTimeout.toMillis(),
        TimeUnit.MILLISECONDS);
    return pending.result;
  }

  private CompletionStage<Void> sendAggregate(
      InstanceState state, EnvironmentId environmentId, List<Entry> entries, boolean grants) {
    if (entries.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    int fixedSize = aggregateFixedSize(environmentId);
    List<List<Entry>> batches = aggregateBatches(entries, grants, fixedSize);
    List<CompletableFuture<Void>> acknowledgements = new ArrayList<>(batches.size());
    for (List<Entry> batch : batches) {
      GrantUpdate.Builder update = GrantUpdate.newBuilder();
      if (grants) {
        batch.forEach(entry -> update.addGrants(entry.grant()));
      } else {
        batch.forEach(entry -> update.addRevoked(entry.grant().getKey()));
      }
      CompletionStage<Void> acknowledgement =
          send(
              state,
              environmentId,
              update.build(),
              grants ? batch : List.of(),
              grants ? List.of() : batch,
              false);
      acknowledgements.add(acknowledgement.toCompletableFuture());
    }
    return CompletableFuture.allOf(acknowledgements.toArray(CompletableFuture[]::new));
  }

  private List<List<Entry>> aggregateBatches(List<Entry> entries, boolean grants, int fixedSize) {
    Map<ByteString, List<Entry>> subjects = new LinkedHashMap<>();
    for (Entry entry : entries) {
      ByteString subjectKey = entry.grant().getKey().getSubjectKey();
      subjects.computeIfAbsent(subjectKey, ignored -> new ArrayList<>()).add(entry);
    }

    List<List<Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    for (List<Entry> subjectEntries : subjects.values()) {
      List<List<Entry>> subjectBatches =
          grants
              ? splitGrantSubject(subjectEntries, fixedSize)
              : splitRevocationSubject(subjectEntries, fixedSize);
      for (List<Entry> subjectBatch : subjectBatches) {
        if (!current.canAddAll(subjectBatch, grants, fixedSize)) {
          if (!current.entries.isEmpty()) {
            batches.add(List.copyOf(current.entries));
            current = new BatchAccumulator();
          }
          if (!current.canAddAll(subjectBatch, grants, fixedSize)) {
            throw new IllegalArgumentException(
                "single grant subject exceeds control message limit");
          }
        }
        current.addAll(subjectBatch, grants);
      }
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  private List<List<Entry>> splitGrantSubject(List<Entry> entries, int fixedSize) {
    Entry connection = null;
    List<Entry> streams = new ArrayList<>();
    for (Entry entry : entries) {
      if (entry.grant().getKey().getStreamType().isEmpty()) {
        connection = entry;
      } else {
        streams.add(entry);
      }
    }
    List<List<Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    if (connection != null) {
      if (!current.canAdd(connection, true, fixedSize)) {
        throw new IllegalArgumentException("connection grant exceeds control message limit");
      }
      current.add(connection, true);
    }
    for (Entry stream : streams) {
      if (!current.canAdd(stream, true, fixedSize)) {
        if (current.entries.isEmpty()) {
          throw new IllegalArgumentException("single grant exceeds control message limit");
        }
        batches.add(List.copyOf(current.entries));
        current = new BatchAccumulator();
      }
      if (!current.canAdd(stream, true, fixedSize)) {
        throw new IllegalArgumentException("single grant exceeds control message limit");
      }
      current.add(stream, true);
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  private List<List<Entry>> splitRevocationSubject(List<Entry> entries, int fixedSize) {
    Entry connection = null;
    List<Entry> streams = new ArrayList<>();
    for (Entry entry : entries) {
      if (entry.grant().getKey().getStreamType().isEmpty()) {
        connection = entry;
      } else {
        streams.add(entry);
      }
    }
    List<List<Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    for (Entry stream : streams) {
      if (!current.canAdd(stream, false, fixedSize)) {
        if (current.entries.isEmpty()) {
          throw new IllegalArgumentException("single revoked grant exceeds control message limit");
        }
        batches.add(List.copyOf(current.entries));
        current = new BatchAccumulator();
      }
      current.add(stream, false);
    }
    if (connection != null) {
      if (!current.canAdd(connection, false, fixedSize)) {
        if (!current.entries.isEmpty()) {
          batches.add(List.copyOf(current.entries));
          current = new BatchAccumulator();
        }
        if (!current.canAdd(connection, false, fixedSize)) {
          throw new IllegalArgumentException(
              "single revoked connection grant exceeds control limit");
        }
      }
      current.add(connection, false);
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  private static int encodedFieldSize(Entry entry, boolean grants) {
    int itemSize =
        grants ? entry.grant().getSerializedSize() : entry.grant().getKey().getSerializedSize();
    return 1 + varintSize(itemSize) + itemSize;
  }

  private int aggregateFixedSize(EnvironmentId environmentId) {
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_UPDATE)
            .setEnvironmentId(environmentId.value().toString())
            .build();
    return envelope.getSerializedSize() + varintSize((130 << 3) | 2);
  }

  private static int varintSize(long value) {
    int size = 1;
    while ((value & ~0x7fL) != 0) {
      size++;
      value >>>= 7;
    }
    return size;
  }

  private boolean aggregateFits(long nestedSize, int fixedSize) {
    return fixedSize + varintSize(nestedSize) + nestedSize <= aggregateMessageLimit;
  }

  private final class BatchAccumulator {
    private final List<Entry> entries = new ArrayList<>();
    private long nestedSize = 1 + varintSize(Long.MAX_VALUE);

    private boolean canAdd(Entry entry, boolean grants, int fixedSize) {
      return aggregateFits(nestedSize + encodedFieldSize(entry, grants), fixedSize);
    }

    private boolean canAddAll(List<Entry> values, boolean grants, int fixedSize) {
      long candidateSize = nestedSize;
      for (Entry entry : values) {
        candidateSize += encodedFieldSize(entry, grants);
      }
      return aggregateFits(candidateSize, fixedSize);
    }

    private void add(Entry entry, boolean grants) {
      nestedSize += encodedFieldSize(entry, grants);
      entries.add(entry);
    }

    private void addAll(List<Entry> values, boolean grants) {
      values.forEach(entry -> add(entry, grants));
    }
  }

  private void timeout(InstanceState state, EnvironmentId environmentId, long sequence) {
    synchronized (state) {
      Pending pending = state.pending.get(sequence);
      if (pending == null
          || !pending.result.completeExceptionally(
              new TimeoutException(
                  "Daemon did not acknowledge grant update within "
                      + ackTimeout.toMillis()
                      + " ms"))) {
        return;
      }
      pending.timedOut = true;
      if (!pending.removed.isEmpty()) {
        pending.removed.forEach(
            entry -> {
              state.entries.remove(entry.grant().getKey());
              state.expiresAtNanos.remove(entry.grant().getKey());
            });
        pending.removed.stream()
            .map(Entry::owner)
            .distinct()
            .filter(
                owner ->
                    state.entries.values().stream()
                        .noneMatch(
                            entry ->
                                entry.owner().equals(owner)
                                    && !entry.grant().getKey().getStreamType().isEmpty()))
            .forEach(state.presentOwners::remove);
        if (!pending.revocationNotified) {
          pending.revocationNotified = true;
          notifyRevocationListeners(pending.removed);
        }
      }
      if (pending.revokeOnTimeout && !pending.added.isEmpty()) {
        List<Entry> compensation =
            pending.added.stream()
                .filter(entry -> !isRetainedConnectionGrant(state, pending, entry))
                .toList();
        GrantUpdate.Builder revoke = GrantUpdate.newBuilder();
        compensation.forEach(entry -> revoke.addRevoked(entry.grant().getKey()));
        send(state, environmentId, revoke.build(), List.of(), compensation, false);
      }
    }
  }

  private void notifyRevocationListeners(List<Entry> removed) {
    REVOCATION_CALLBACKS.execute(
        () ->
            removed.forEach(
                entry -> revocationListeners.forEach(listener -> listener.accept(entry))));
  }

  private static boolean isRetainedConnectionGrant(
      InstanceState state, Pending timedOut, Entry entry) {
    if (!entry.grant().getKey().getStreamType().isEmpty()) {
      return false;
    }
    byte[] subjectKey = entry.grant().getKey().getSubjectKey().toByteArray();
    return state.entries.values().stream()
            .anyMatch(
                candidate ->
                    !candidate.grant().getKey().getStreamType().isEmpty()
                        && Arrays.equals(
                            candidate.grant().getKey().getSubjectKey().toByteArray(), subjectKey)
                        && timedOut.added.stream()
                            .noneMatch(
                                added -> added.grant().getKey().equals(candidate.grant().getKey())))
        || state.pending.values().stream()
            .filter(candidate -> candidate != timedOut && !candidate.timedOut)
            .flatMap(candidate -> candidate.added.stream())
            .anyMatch(
                candidate ->
                    !candidate.grant().getKey().getStreamType().isEmpty()
                        && Arrays.equals(
                            candidate.grant().getKey().getSubjectKey().toByteArray(), subjectKey));
  }

  void renewNow() {
    renewPresentEntries();
  }

  private void renewPresentEntries() {
    for (Map.Entry<InstanceKey, InstanceState> item : instances.entrySet()) {
      InstanceState state = item.getValue();
      boolean unbound;
      synchronized (state) {
        pruneExpired(state);
        unbound = state.sender == null;
        if (!unbound && !state.entries.isEmpty()) {
          List<Entry> entries =
              state.entries.values().stream()
                  .filter(entry -> isHolderPresent(state, entry))
                  .toList();
          if (!entries.isEmpty()) {
            sendAggregate(state, item.getKey().environmentId(), entries, true);
          }
        }
      }
      if (unbound) {
        reclaimIdleUnbound(item.getKey(), state);
      }
    }
  }

  private void reclaimIdleUnbound(InstanceKey key, InstanceState expected) {
    instances.computeIfPresent(
        key,
        (ignored, state) -> {
          if (state != expected) {
            return state;
          }
          synchronized (state) {
            pruneExpired(state);
            if (isIdleUnbound(state)) {
              state.presentOwners.clear();
              return null;
            }
            return state;
          }
        });
  }

  private static boolean isIdleUnbound(InstanceState state) {
    return state.sender == null
        && state.entries.isEmpty()
        && state.pending.isEmpty()
        && state.endedOwners.isEmpty();
  }

  private boolean isHolderPresent(InstanceState state, Entry entry) {
    if (!entry.grant().getKey().getStreamType().isEmpty()) {
      return state.presentOwners.contains(entry.owner());
    }
    byte[] subjectKey = entry.grant().getKey().getSubjectKey().toByteArray();
    return state.entries.values().stream()
        .anyMatch(
            candidate ->
                !candidate.grant().getKey().getStreamType().isEmpty()
                    && Arrays.equals(
                        candidate.grant().getKey().getSubjectKey().toByteArray(), subjectKey)
                    && state.presentOwners.contains(candidate.owner()));
  }

  private void pruneExpired(InstanceState state) {
    long now = System.nanoTime();
    state
        .expiresAtNanos
        .entrySet()
        .removeIf(
            expiry -> {
              if (expiry.getValue() > now) {
                return false;
              }
              state.entries.remove(expiry.getKey());
              return true;
            });
    state
        .endedOwners
        .entrySet()
        .removeIf(
            ended ->
                ended.getValue() <= now
                    && state.entries.values().stream()
                        .noneMatch(entry -> entry.owner().equals(ended.getKey()))
                    && state.pending.values().stream()
                        .flatMap(pending -> pending.added.stream())
                        .noneMatch(entry -> entry.owner().equals(ended.getKey())));
  }

  private InstanceState requireBound(EnvironmentId environmentId, String daemonInstanceId) {
    InstanceState state = instances.get(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null || state.sender == null) {
      throw new IllegalStateException("Daemon control connection is not available");
    }
    return state;
  }

  private static void detachPending(InstanceState state, List<Pending> failed) {
    failed.addAll(state.pending.values());
    state.pending.clear();
  }

  private static void failPending(List<Pending> failed, RuntimeException error) {
    failed.forEach(pending -> pending.result.completeExceptionally(error));
  }

  @Override
  public void close() {
    renewalTask.cancel(false);
    List<Pending> failed = new ArrayList<>();
    instances
        .values()
        .forEach(
            state -> {
              synchronized (state) {
                detachPending(state, failed);
              }
            });
    failPending(failed, new IllegalStateException("grant registry closed"));
  }
}
