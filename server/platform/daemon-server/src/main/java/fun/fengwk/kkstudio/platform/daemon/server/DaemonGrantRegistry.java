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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import java.util.concurrent.locks.ReentrantLock;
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

  public record ReconcileSnapshot(List<Entry> entries, Set<UUID> userIds) {
    public ReconcileSnapshot {
      entries = List.copyOf(entries);
      userIds = Set.copyOf(userIds);
    }
  }

  @FunctionalInterface
  interface Sender {
    DaemonOfferResult send(Envelope envelope);
  }

  private record InstanceKey(EnvironmentId environmentId, String daemonInstanceId) {}

  private static final class Pending {
    private final CompletableFuture<Void> result = new CompletableFuture<>();
    private final List<Entry> added;
    private final List<Entry> removed;
    private final boolean upsert;
    private boolean timedOut;
    private boolean revocationNotified;

    private Pending(List<Entry> added, List<Entry> removed, boolean upsert) {
      this.added = List.copyOf(added);
      this.removed = List.copyOf(removed);
      this.upsert = upsert;
    }
  }

  private static final class InstanceState {
    private final ReentrantLock lock = new ReentrantLock();
    private Sender sender;
    private long sequence;
    private boolean retired;
    private final Map<GrantKey, Entry> entries = new HashMap<>();
    private final Map<GrantKey, Long> expiresAtNanos = new HashMap<>();
    // Count acknowledged streams and queued explicit upserts, never shared connections or renewals.
    private final Map<Owner, Integer> streamCounts = new HashMap<>();
    private final Set<Owner> presentOwners = new HashSet<>();
    private final Map<Owner, Long> endedOwners = new HashMap<>();
    private final Map<Long, Pending> pending = new HashMap<>();
    // Ordered ACKs: only the latest explicit change can unblock a key for renewal.
    private final Map<GrantKey, Pending> changes = new HashMap<>();

    private InstanceState(Sender sender) {
      this.sender = sender;
    }

    private void retain(Entry entry) {
      if (!entry.grant().getKey().getStreamType().isEmpty()) {
        streamCounts.merge(entry.owner(), 1, Integer::sum);
        presentOwners.add(entry.owner());
      }
    }

    private void release(Entry entry) {
      if (entry != null && !entry.grant().getKey().getStreamType().isEmpty()) {
        Integer remaining =
            streamCounts.compute(entry.owner(), (owner, count) -> count == 1 ? null : count - 1);
        if (remaining == null) {
          presentOwners.remove(entry.owner());
        }
      }
    }

    private void remove(Entry entry) {
      GrantKey key = entry.grant().getKey();
      release(entries.remove(key));
      expiresAtNanos.remove(key);
    }

    private void track(Pending update) {
      if (update.upsert) {
        update.added.forEach(
            entry -> {
              retain(entry);
              changes.put(entry.grant().getKey(), update);
            });
      }
      update.removed.forEach(entry -> changes.put(entry.grant().getKey(), update));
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
  private final Consumer<Runnable> scheduleTimeout;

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
    this(
        ackTimeout,
        grantLease,
        aggregateMessageLimit,
        task -> TIMER.schedule(task, ackTimeout.toMillis(), TimeUnit.MILLISECONDS));
  }

  DaemonGrantRegistry(
      Duration ackTimeout,
      Duration grantLease,
      int aggregateMessageLimit,
      Consumer<Runnable> scheduleTimeout) {
    this.scheduleTimeout = scheduleTimeout;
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
    List<Pending> failed = new ArrayList<>();
    InstanceState state = lockOrCreate(new InstanceKey(environmentId, daemonInstanceId), sender);
    try {
      state.sender = sender;
      state.sequence = 0;
      detachPending(state, failed);
    } finally {
      state.lock.unlock();
    }
    failPending(failed, new IllegalStateException("control connection replaced"));
  }

  void unbind(EnvironmentId environmentId, String daemonInstanceId, Sender sender) {
    InstanceKey key = new InstanceKey(environmentId, daemonInstanceId);
    List<Pending> failed = new ArrayList<>();
    InstanceState state = lockExisting(key);
    if (state != null) {
      try {
        if (state.sender == sender) {
          state.sender = null;
          detachPending(state, failed);
        }
        pruneExpired(state);
        if (isIdleUnbound(state)) {
          state.presentOwners.clear();
          state.retired = true;
          instances.remove(key, state);
        }
      } finally {
        state.lock.unlock();
      }
    }
    failPending(failed, new IllegalStateException("control connection closed"));
  }

  /** Upsert a grant; completion means that the Daemon applied and acknowledged the update. */
  public CompletionStage<Void> upsert(
      EnvironmentId environmentId, String daemonInstanceId, Owner owner, Grant grant) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(grant, "grant");
    InstanceState state = lockRequired(environmentId, daemonInstanceId);
    try {
      if (state.sender == null) {
        throw new IllegalStateException("Daemon control connection is not available");
      }
      if (disabledUsers.contains(owner.userId())) {
        return CompletableFuture.failedFuture(new IllegalStateException("grant owner is disabled"));
      }
      pruneExpired(state);
      if (state.endedOwners.containsKey(owner)) {
        return CompletableFuture.failedFuture(new IllegalStateException("grant holder has ended"));
      }
      Entry previous = state.entries.get(grant.getKey());
      if (previous != null
          && previous.grant().equals(grant)
          && previous.owner().equals(owner)
          && !state.changes.containsKey(grant.getKey())) {
        if (!grant.getKey().getStreamType().isEmpty()) {
          state.presentOwners.add(owner);
        }
        return CompletableFuture.completedFuture(null);
      }
      List<Entry> added = new ArrayList<>();
      added.add(new Entry(environmentId, daemonInstanceId, owner, grant));
      GrantUpdate.Builder update = GrantUpdate.newBuilder().addGrants(grant);
      if (!grant.getKey().getStreamType().isEmpty()) {
        GrantKey connectionKey =
            GrantKey.newBuilder().setSubjectKey(grant.getKey().getSubjectKey()).build();
        Entry connectionEntry = state.entries.get(connectionKey);
        if (connectionEntry == null
            || !connectionEntry.owner().equals(owner)
            || state.changes.containsKey(connectionKey)) {
          Grant connectionGrant = Grant.newBuilder().setKey(connectionKey).build();
          added.add(new Entry(environmentId, daemonInstanceId, owner, connectionGrant));
          update.addGrants(connectionGrant);
        }
      }
      return send(state, environmentId, update.build(), added, List.of(), true);
    } finally {
      state.lock.unlock();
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
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return CompletableFuture.completedFuture(null);
    }
    try {
      state.endedOwners.put(owner, System.nanoTime() + grantLease.toNanos());
      state.presentOwners.remove(owner);
      if (state.sender == null) {
        List<Entry> removed =
            selectEntriesToRemove(state, entry -> entry.owner().equals(owner), false);
        removed.forEach(state::remove);
        if (!removed.isEmpty()) {
          notifyRevocationListeners(removed);
          return CompletableFuture.failedFuture(
              new IllegalStateException("Daemon disconnected; grants will lapse"));
        }
        return CompletableFuture.completedFuture(null);
      }
      pruneExpired(state);
      return revokeLocked(
          environmentId, daemonInstanceId, state, entry -> entry.owner().equals(owner), false);
    } finally {
      state.lock.unlock();
    }
  }

  /** Revoke all entries matching a predicate and wait asynchronously for application. */
  public CompletionStage<Void> revoke(
      EnvironmentId environmentId, String daemonInstanceId, Predicate<Entry> predicate) {
    Objects.requireNonNull(predicate, "predicate");
    InstanceState state = lockRequired(environmentId, daemonInstanceId);
    try {
      pruneExpired(state);
      return revokeLocked(environmentId, daemonInstanceId, state, predicate, true);
    } finally {
      state.lock.unlock();
    }
  }

  /** Prevent future grants and revoke every current grant owned by a disabled account. */
  public void disableUser(UUID userId) {
    Objects.requireNonNull(userId, "userId");
    disabledUsers.add(userId);
    instances.forEach(
        (key, state) -> {
          state.lock.lock();
          try {
            if (state.retired) {
              return;
            }
            pruneExpired(state);
            revokeLocked(
                    key.environmentId(),
                    key.daemonInstanceId(),
                    state,
                    entry -> userId.equals(entry.owner().userId()),
                    false)
                .whenComplete(
                    (ignored, failure) -> {
                      if (failure != null) {
                        forgetUserEntries(state, userId);
                      }
                    });
          } finally {
            state.lock.unlock();
          }
        });
  }

  /** Allow new grants after the account is explicitly enabled again. */
  public void enableUser(UUID userId) {
    disabledUsers.remove(Objects.requireNonNull(userId, "userId"));
  }

  private void forgetUserEntries(InstanceState state, UUID userId) {
    state.lock.lock();
    try {
      List<Entry> removed =
          selectEntriesToRemove(state, entry -> userId.equals(entry.owner().userId()), false);
      removed.forEach(state::remove);
      if (!removed.isEmpty()) {
        notifyRevocationListeners(removed);
      }
    } finally {
      state.lock.unlock();
    }
  }

  private CompletionStage<Void> revokeLocked(
      EnvironmentId environmentId,
      String daemonInstanceId,
      InstanceState state,
      Predicate<Entry> predicate,
      boolean includePending) {
    List<Entry> removed = selectEntriesToRemove(state, predicate, includePending);
    if (removed.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    if (state.sender == null) {
      removed.forEach(state::remove);
      notifyRevocationListeners(removed);
      return CompletableFuture.completedFuture(null);
    }
    return sendAggregate(state, environmentId, removed, false);
  }

  // includePending 同时选中已发送、尚未确认的新增授权，撤销帧排在新增帧之后。
  private List<Entry> selectEntriesToRemove(
      InstanceState state, Predicate<Entry> predicate, boolean includePending) {
    Set<GrantKey> keys = new LinkedHashSet<>(state.entries.keySet());
    if (includePending) {
      keys.addAll(state.changes.keySet());
    }
    List<Entry> removed = new ArrayList<>();
    for (GrantKey key : keys) {
      Entry current = currentEntry(state, key);
      if (current != null && predicate.test(current)) {
        removed.add(current);
      }
    }
    return withLastConnections(state, removed);
  }

  // Revocations are queued after earlier updates, even if their ACKs have not arrived yet.
  private static Entry currentEntry(InstanceState state, GrantKey key) {
    Pending change = state.changes.get(key);
    if (change == null) {
      return state.entries.get(key);
    }
    if (!change.upsert || change.timedOut) {
      return null;
    }
    return change.added.stream()
        .filter(entry -> entry.grant().getKey().equals(key))
        .findFirst()
        .orElseThrow();
  }

  private List<Entry> withLastConnections(InstanceState state, List<Entry> removed) {
    if (removed.isEmpty()) {
      return removed;
    }
    List<Entry> result = new ArrayList<>();
    Set<GrantKey> removedStreams = new HashSet<>();
    Map<ByteString, Entry> connections = new LinkedHashMap<>();
    for (Entry entry : removed) {
      GrantKey key = entry.grant().getKey();
      if (key.getStreamType().isEmpty()) {
        connections.put(key.getSubjectKey(), entry);
      } else {
        result.add(entry);
        removedStreams.add(key);
        connections.computeIfAbsent(
            key.getSubjectKey(),
            subject -> currentEntry(state, GrantKey.newBuilder().setSubjectKey(subject).build()));
      }
    }
    // A queued change supersedes both the acknowledged entry and all older pending frames.
    for (GrantKey key : state.entries.keySet()) {
      if (!key.getStreamType().isEmpty()
          && !removedStreams.contains(key)
          && !state.changes.containsKey(key)) {
        connections.remove(key.getSubjectKey());
      }
    }
    for (GrantKey key : state.changes.keySet()) {
      if (key.getStreamType().isEmpty()
          || removedStreams.contains(key)
          || !connections.containsKey(key.getSubjectKey())) {
        continue;
      }
      Entry current = currentEntry(state, key);
      if (current != null
          && !state.endedOwners.containsKey(current.owner())
          && !disabledUsers.contains(current.owner().userId())) {
        connections.remove(key.getSubjectKey());
      }
    }
    result.addAll(connections.values());
    return result;
  }

  public Optional<Entry> find(
      EnvironmentId environmentId, String daemonInstanceId, Predicate<Entry> predicate) {
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return Optional.empty();
    }
    try {
      pruneExpired(state);
      return state.entries.values().stream().filter(predicate).findFirst();
    } finally {
      state.lock.unlock();
    }
  }

  /** Mark a holder absent to stop renewal; its last acknowledged lease then lapses naturally. */
  public void setHolderPresent(Owner owner, boolean present) {
    setHoldersPresent(Map.of(owner, present));
  }

  /** Apply decisions only to live stream holders, without visiting every instance per owner. */
  public void setHoldersPresent(Map<Owner, Boolean> decisions) {
    if (decisions.isEmpty()) {
      return;
    }
    for (InstanceState state : instances.values()) {
      state.lock.lock();
      try {
        if (state.retired) {
          continue;
        }
        var holders = state.streamCounts.keySet();
        var candidates = decisions.size() < holders.size() ? decisions.keySet() : holders;
        for (Owner owner : candidates) {
          Boolean present = decisions.get(owner);
          if (present == null) {
            continue;
          }
          if (present
              && holders.contains(owner)
              && !state.endedOwners.containsKey(owner)
              && !disabledUsers.contains(owner.userId())) {
            state.presentOwners.add(owner);
          } else {
            state.presentOwners.remove(owner);
          }
        }
      } finally {
        state.lock.unlock();
      }
    }
  }

  void resend(EnvironmentId environmentId, String daemonInstanceId, Sender sender) {
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return;
    }
    try {
      if (state.sender != sender) {
        return;
      }
      pruneExpired(state);
      renew(state, environmentId);
    } finally {
      state.lock.unlock();
    }
  }

  public List<Entry> entries() {
    List<Entry> snapshot = new ArrayList<>();
    instances.forEach(
        (key, state) -> {
          state.lock.lock();
          try {
            if (state.retired) {
              return;
            }
            pruneExpired(state);
            snapshot.addAll(state.entries.values());
          } finally {
            state.lock.unlock();
          }
        });
    return List.copyOf(snapshot);
  }

  /** Read committed entries and tracked accounts together under each instance lock. */
  public ReconcileSnapshot reconcileSnapshot() {
    List<Entry> entries = new ArrayList<>();
    Set<UUID> userIds = new HashSet<>(disabledUsers);
    for (InstanceState state : instances.values()) {
      state.lock.lock();
      try {
        if (state.retired) {
          continue;
        }
        pruneExpired(state);
        for (Entry entry : state.entries.values()) {
          entries.add(entry);
          userIds.add(entry.owner().userId());
        }
        for (Pending pending : state.pending.values()) {
          for (Entry entry : pending.added) {
            userIds.add(entry.owner().userId());
          }
        }
      } finally {
        state.lock.unlock();
      }
    }
    return new ReconcileSnapshot(entries, userIds);
  }

  public List<Entry> entries(EnvironmentId environmentId, String daemonInstanceId) {
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      return List.of();
    }
    try {
      pruneExpired(state);
      return List.copyOf(state.entries.values());
    } finally {
      state.lock.unlock();
    }
  }

  /** Called by the bound control session for each GRANT_ACK. */
  void acknowledge(
      EnvironmentId environmentId, String daemonInstanceId, Sender sender, long sequence) {
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      throw new IllegalStateException("grant acknowledgement has no registered daemon");
    }
    Pending pending;
    boolean notifyRevocation;
    List<Entry> invalidatedAdditions;
    try {
      if (state.sender == null || state.sender != sender) {
        throw new IllegalStateException("grant acknowledgement from inactive control connection");
      }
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
            state.changes.remove(entry.grant().getKey(), pending);
            state.remove(entry);
          });
      invalidatedAdditions = new ArrayList<>();
      long expiresAt = System.nanoTime() + grantLease.toNanos();
      for (Entry entry : pending.added) {
        GrantKey key = entry.grant().getKey();
        state.changes.remove(key, pending);
        if (!pending.upsert) {
          // Renewal only extends the exact snapshot sent, never ownership or presence.
          if (state.entries.get(key) == entry) {
            state.expiresAtNanos.put(key, expiresAt);
          }
        } else if (!pending.timedOut) {
          boolean invalidated =
              state.endedOwners.containsKey(entry.owner())
                  || disabledUsers.contains(entry.owner().userId());
          Pending laterChange = state.changes.get(key);
          if (laterChange != null && !laterChange.upsert) {
            // A queued revocation supersedes this addition; never retain or renew it.
            state.remove(entry);
            state.release(entry);
            if (invalidated) {
              invalidatedAdditions.add(entry);
            }
          } else if (invalidated) {
            state.release(entry);
            invalidatedAdditions.add(entry);
          } else {
            state.release(state.entries.put(key, entry));
            state.expiresAtNanos.put(key, expiresAt);
          }
        }
      }
      if (!invalidatedAdditions.isEmpty()) {
        compensate(state, environmentId, pending, invalidatedAdditions);
      }
      notifyRevocation = !pending.revocationNotified && !pending.removed.isEmpty();
      pending.revocationNotified = true;
    } finally {
      state.lock.unlock();
    }
    TIMER.execute(
        () -> {
          if (pending.timedOut) {
            return;
          }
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
      boolean upsert) {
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
    Pending pending = new Pending(added, removed, upsert);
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
    state.track(pending);
    scheduleTimeout.accept(() -> timeout(state, environmentId, sequence, pending));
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

  private void timeout(
      InstanceState state, EnvironmentId environmentId, long sequence, Pending pending) {
    state.lock.lock();
    try {
      if (state.pending.get(sequence) != pending || pending.timedOut) {
        return;
      }
      pending.timedOut = true;
      if (!pending.removed.isEmpty()) {
        pending.removed.forEach(state::remove);
        if (!pending.revocationNotified) {
          pending.revocationNotified = true;
          notifyRevocationListeners(pending.removed);
        }
      }
      if (pending.upsert) {
        pending.added.forEach(state::release);
        compensate(state, environmentId, pending, pending.added);
      }
    } finally {
      state.lock.unlock();
    }
    pending.result.completeExceptionally(
        new TimeoutException(
            "Daemon did not acknowledge grant update within " + ackTimeout.toMillis() + " ms"));
  }

  private void compensate(
      InstanceState state, EnvironmentId environmentId, Pending pending, List<Entry> additions) {
    List<Entry> compensation =
        withLastConnections(
            state,
            additions.stream()
                .filter(
                    entry -> state.changes.getOrDefault(entry.grant().getKey(), pending) == pending)
                .toList());
    if (!compensation.isEmpty()) {
      GrantUpdate.Builder revoke = GrantUpdate.newBuilder();
      compensation.forEach(entry -> revoke.addRevoked(entry.grant().getKey()));
      send(state, environmentId, revoke.build(), List.of(), compensation, false);
    }
  }

  private void notifyRevocationListeners(List<Entry> removed) {
    REVOCATION_CALLBACKS.execute(
        () ->
            removed.forEach(
                entry -> revocationListeners.forEach(listener -> listener.accept(entry))));
  }

  private void renewPresentEntries() {
    for (Map.Entry<InstanceKey, InstanceState> item : instances.entrySet()) {
      InstanceState state = item.getValue();
      boolean unbound;
      state.lock.lock();
      try {
        if (state.retired) {
          continue;
        }
        pruneExpired(state);
        unbound = state.sender == null;
        if (!unbound && !state.entries.isEmpty()) {
          renew(state, item.getKey().environmentId());
        }
      } finally {
        state.lock.unlock();
      }
      if (unbound) {
        reclaimIdleUnbound(item.getKey(), state);
      }
    }
  }

  private void reclaimIdleUnbound(InstanceKey key, InstanceState expected) {
    if (instances.get(key) != expected) {
      return;
    }
    expected.lock.lock();
    try {
      if (expected.retired) {
        return;
      }
      pruneExpired(expected);
      if (isIdleUnbound(expected)) {
        expected.presentOwners.clear();
        expected.retired = true;
        instances.remove(key, expected);
      }
    } finally {
      expected.lock.unlock();
    }
  }

  private static boolean isIdleUnbound(InstanceState state) {
    return state.sender == null
        && state.entries.isEmpty()
        && state.pending.isEmpty()
        && state.endedOwners.isEmpty();
  }

  private void renew(InstanceState state, EnvironmentId environmentId) {
    List<Entry> snapshot = new ArrayList<>();
    Set<ByteString> subjects = new HashSet<>();
    for (Entry entry : state.entries.values()) {
      GrantKey key = entry.grant().getKey();
      if (!key.getStreamType().isEmpty()
          && !state.changes.containsKey(key)
          && state.presentOwners.contains(entry.owner())) {
        snapshot.add(entry);
        subjects.add(key.getSubjectKey());
      }
    }
    for (ByteString subject : subjects) {
      GrantKey key = GrantKey.newBuilder().setSubjectKey(subject).build();
      Entry connection = state.entries.get(key);
      Pending change = state.changes.get(key);
      if (connection != null
          && (change == null
              || change.upsert
                  && change.added.stream()
                      .anyMatch(entry -> entry.grant().equals(connection.grant())))) {
        snapshot.add(connection);
      }
    }
    sendAggregate(state, environmentId, snapshot, true);
  }

  private void pruneExpired(InstanceState state) {
    long now = System.nanoTime();
    state
        .expiresAtNanos
        .entrySet()
        .removeIf(
            expiry -> {
              if (!deadlinePassed(now, expiry.getValue())) {
                return false;
              }
              state.release(state.entries.remove(expiry.getKey()));
              return true;
            });
    state
        .endedOwners
        .entrySet()
        .removeIf(
            ended ->
                deadlinePassed(now, ended.getValue())
                    && state.entries.values().stream()
                        .noneMatch(entry -> entry.owner().equals(ended.getKey()))
                    && state.pending.values().stream()
                        .flatMap(pending -> pending.added.stream())
                        .noneMatch(entry -> entry.owner().equals(ended.getKey())));
  }

  static boolean deadlinePassed(long now, long deadline) {
    return now - deadline >= 0;
  }

  /** 返回时已持有锁，调用方负责释放。 */
  private InstanceState lockExisting(InstanceKey key) {
    for (; ; ) {
      InstanceState state = instances.get(key);
      if (state == null) {
        return null;
      }
      state.lock.lock();
      if (!state.retired) {
        return state;
      }
      state.lock.unlock();
    }
  }

  /** 返回时已持有锁，调用方负责释放。 */
  private InstanceState lockOrCreate(InstanceKey key, Sender sender) {
    for (; ; ) {
      InstanceState state = instances.computeIfAbsent(key, ignored -> new InstanceState(sender));
      state.lock.lock();
      if (!state.retired) {
        return state;
      }
      state.lock.unlock();
    }
  }

  /** 返回时已持有锁，调用方负责释放。 */
  private InstanceState lockRequired(EnvironmentId environmentId, String daemonInstanceId) {
    InstanceState state = lockExisting(new InstanceKey(environmentId, daemonInstanceId));
    if (state == null) {
      throw new IllegalStateException("Daemon control connection is not available");
    }
    return state;
  }

  private void detachPending(InstanceState state, List<Pending> failed) {
    List<Entry> revoked = new ArrayList<>();
    for (Pending pending : state.pending.values()) {
      if (pending.upsert) {
        for (Entry entry : pending.added) {
          if (!pending.timedOut) {
            state.release(entry);
          }
          // The Daemon may already have applied the replacement before disconnecting.
          if (!entry.grant().getKey().getStreamType().isEmpty()) {
            state.remove(entry);
          }
        }
      }
      if (!pending.revocationNotified) {
        revoked.addAll(pending.removed);
      }
    }
    failed.addAll(state.pending.values());
    state.pending.clear();
    state.changes.clear();
    // A failed upsert can no longer keep a connection alive for a queued revocation.
    if (!revoked.isEmpty()) {
      List<Entry> removed = withLastConnections(state, revoked);
      removed.forEach(state::remove);
      notifyRevocationListeners(removed);
    }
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
              state.lock.lock();
              try {
                if (state.retired) {
                  return;
                }
                detachPending(state, failed);
              } finally {
                state.lock.unlock();
              }
            });
    failPending(failed, new IllegalStateException("grant registry closed"));
  }
}
