package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/** Creates independently runnable execution roots before the first turn is visible to workers. */
final class NewExecutionRoots {
  private NewExecutionRoots() {}

  static Optional<TurnReceipt> createSession(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      String sessionName,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<UUID> insertPlacement,
      AcceptancePreflight preflight,
      DriverRegistry drivers) {
    String name = Names.normalize(sessionName);
    String hash =
        hash(
            "SESSION",
            threadId,
            firstTurn,
            sessionId,
            name,
            firstTurn == null ? initialSettings : null);
    lockTrees(tx, sessionId, threadId);
    var existing = tx.threads().find(threadId).orElse(null);
    if (existing != null) {
      requireSameCreation(existing, hash);
      return firstTurn == null ? Optional.empty() : Optional.of(replay(tx, existing, firstTurn));
    }
    if (tx.sessions().find(sessionId).isPresent()) {
      throw conflict(HarnessConflictReason.THREAD_ID_REUSED, "Session ID is already in use");
    }
    var settings =
        firstTurn == null
            ? Objects.requireNonNull(initialSettings, "initialSettings")
            : new BranchSettings(firstTurn.agent().agentId(), firstTurn.modelOverride());
    long authorizationEpoch = firstTurn == null ? 0 : tx.freezeAuthorizationEpoch();
    var thread =
        createSession(
            tx, sessionId, threadId, name, hash, settings, insertPlacement, (head, now) -> head);
    return firstTurn == null
        ? Optional.empty()
        : Optional.of(
            TurnAdmission.submitFirst(
                tx,
                thread,
                firstTurn.at(threadId, thread.headEntryId()),
                preflight,
                drivers,
                authorizationEpoch));
  }

  /**
   * Creates an idle target session whose head is the visible source history. Replay returns the
   * original thread and does not copy or retain again.
   */
  static ThreadState createForkedSession(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      String sessionName,
      UUID sourceThreadId,
      UUID turnEndEntryId,
      Consumer<UUID> insertPlacement,
      BiConsumer<UUID, List<Entry>> retainCopied) {
    String name = Names.normalize(sessionName);
    String hash =
        hash(
            "IDLE_FORK",
            threadId,
            null,
            sourceThreadId,
            turnEndEntryId,
            Objects.requireNonNull(sessionId, "sessionId"),
            name);
    var replay = lockAndReplayIdleRoot(tx, sourceThreadId, threadId, sessionId, hash);
    if (replay != null) {
      return replay;
    }
    if (tx.sessions().find(sessionId).isPresent()) {
      throw idleRootIdReused();
    }
    var source = lockIdleSource(tx, sourceThreadId);
    Entry cut = requireTurnEndCut(tx, source, turnEndEntryId);
    var settings = VisibleHistory.sharedSettings(tx.entries().loadBranchSettings(cut.id()));
    return createSession(
        tx,
        sessionId,
        threadId,
        name,
        hash,
        settings,
        insertPlacement,
        (root, now) -> {
          List<Entry> copied =
              SessionForkCopy.copyEffectiveContext(
                  tx, sessionId, root, tx.entries().loadPath(cut.id()), now);
          retainCopied.accept(sessionId, copied);
          return copied.getLast().id();
        });
  }

  private static ThreadState createSession(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      String name,
      String hash,
      BranchSettings settings,
      Consumer<UUID> insertPlacement,
      BiFunction<UUID, Instant, UUID> initialHead) {
    var now = tx.now();
    if (!tx.sessions().insertIfAbsent(new Session(sessionId, name, now))) {
      throw idleRootIdReused();
    }
    // The placement foreign key is checked immediately. Product locks precede this call.
    insertPlacement.accept(sessionId);
    UUID root = tx.nextId();
    tx.entries().insert(new Entry(root, sessionId, null, new RootPayload(settings), now));
    UUID head = initialHead.apply(root, now);
    return insertIdleRoot(tx, sessionId, threadId, head, Names.rootThreadName(), hash, null, now);
  }

  static TurnReceipt createBranch(
      HarnessStore.Transaction tx,
      UUID sourceThreadId,
      UUID expectedHeadEntryId,
      UUID turnEndEntryId,
      UUID threadId,
      String threadName,
      OpeningTurn firstTurn,
      AcceptancePreflight preflight,
      DriverRegistry drivers) {
    if ((expectedHeadEntryId == null) == (turnEndEntryId == null)) {
      throw DomainException.validation(
          "cut", "Specify exactly one current head or historical turn end");
    }
    Objects.requireNonNull(firstTurn, "firstTurn");
    String name = Names.normalize(threadName);
    String hash =
        hash(
            "BRANCH",
            threadId,
            firstTurn,
            sourceThreadId,
            expectedHeadEntryId,
            turnEndEntryId,
            name);
    lockTrees(tx, sourceThreadId, threadId);
    var existing = tx.threads().find(threadId).orElse(null);
    if (existing != null) {
      requireSameCreation(existing, hash);
      return replay(tx, existing, firstTurn);
    }
    var source =
        tx.threads()
            .find(sourceThreadId)
            .filter(t -> t.kind() == ThreadKind.USER && t.id().equals(t.rootThreadId()))
            .orElseThrow(
                () -> DomainException.notFound("thread", "public source thread does not exist"));
    tx.sessions().lockForUpdate(source.sessionId()).orElseThrow();
    // The Thread row lock is required: simple head advancement need not acquire the tree lock.
    source = tx.threads().lock(sourceThreadId).orElseThrow();
    if (expectedHeadEntryId != null && !expectedHeadEntryId.equals(source.headEntryId())) {
      throw conflict(
          HarnessConflictReason.TURN_HEAD_CHANGED, "source Thread head no longer matches");
    }
    Entry cut =
        requireTurnEndCut(
            tx, source, expectedHeadEntryId == null ? turnEndEntryId : expectedHeadEntryId);
    if (tx.threads().listBySession(source.sessionId()).stream()
        .anyMatch(t -> t.parentThreadId() == null && t.name().equals(name))) {
      throw conflict(HarnessConflictReason.THREAD_NAME_CONFLICT, "thread name already exists");
    }
    long authorizationEpoch = tx.freezeAuthorizationEpoch();
    var thread =
        insertIdleRoot(tx, source.sessionId(), threadId, cut.id(), name, hash, null, tx.now());
    return TurnAdmission.submitFirst(
        tx, thread, firstTurn.at(threadId, cut.id()), preflight, drivers, authorizationEpoch);
  }

  /**
   * Creates or replays a plugin prompt task. Session, root Thread, initial command, and
   * receipt-only Join all use {@code taskId} as their identity; the tree lock is acquired before
   * checking for an existing Join.
   */
  static ThreadState startPluginTask(
      HarnessStore.Transaction tx,
      UUID taskId,
      UUID agentId,
      String title,
      Function<ThreadState, UserMessageCommandPayload> input) {
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(input, "input");
    String name = Names.normalize(title);
    ThreadTreeLocking.lockTreeAndAncestors(tx, taskId);
    if (tx.joins().find(taskId).isPresent()) {
      return tx.threads().find(taskId).orElseThrow();
    }
    if (tx.threads().find(taskId).isPresent() || tx.sessions().find(taskId).isPresent()) {
      throw conflict(
          HarnessConflictReason.THREAD_ID_REUSED, "plugin task identity is already in use");
    }
    Instant now = tx.now();
    tx.sessions().insert(new Session(taskId, name, now));
    UUID rootEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                rootEntryId,
                taskId,
                null,
                new RootPayload(new BranchSettings(agentId, null)),
                now));
    ThreadState thread =
        new ThreadState(
            taskId,
            taskId,
            null,
            rootEntryId,
            null,
            name,
            taskId,
            null,
            ThreadKind.PLUGIN_TASK,
            null,
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    UserMessageCommandPayload payload =
        Objects.requireNonNull(input.apply(thread), "input payload");
    String commandHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
    var command = ThreadInputs.accept(tx, thread, payload, taskId, commandHash, null, false, now);
    tx.joins()
        .insert(
            new ThreadJoin(
                taskId,
                null,
                taskId,
                command.sequence(),
                null,
                0,
                null,
                null,
                null,
                now,
                now,
                JoinDelivery.RECEIPT_ONLY,
                name,
                null));
    return tx.threads().find(taskId).orElseThrow();
  }

  private static void lockTrees(HarnessStore.Transaction tx, UUID first, UUID second) {
    Stream.of(first, second)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .forEach(tx.threads()::lockTree);
  }

  private static String hash(String kind, UUID threadId, OpeningTurn firstTurn, Object... values) {
    var json = HarnessJson.STRICT_DECIMAL.createArrayNode().add(kind).add(threadId.toString());
    for (Object value : values) {
      json.add(HarnessJson.STRICT_DECIMAL.valueToTree(value));
    }
    if (firstTurn != null) {
      json.add(firstTurn.actorId().toString()).add(firstTurn.idempotencyKey().toString());
      // The start payload has no client head. Creation intent includes the actual cut separately.
      json.add(
          TurnAdmission.requestDigest(
              firstTurn.at(threadId, threadId),
              new UserMessageCommandPayload(firstTurn.message())));
    }
    return Sha256.hex(json.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void requireSameCreation(ThreadState existing, String hash) {
    if (!hash.equals(existing.creationRequestHash())) {
      throw conflict(
          HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, "execution creation request changed");
    }
  }

  private static TurnReceipt replay(
      HarnessStore.Transaction tx, ThreadState thread, OpeningTurn opening) {
    var command =
        tx.commands().findByIdempotencyKey(thread.id(), opening.idempotencyKey()).orElseThrow();
    return TurnAdmission.receipt(tx, thread, command);
  }

  private static DomainException conflict(HarnessConflictReason reason, String detail) {
    return DomainException.conflict(reason.name(), detail);
  }

  private static ThreadState insertIdleRoot(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      UUID headId,
      String name,
      String hash,
      UUID yoloEnabledBy,
      Instant now) {
    ThreadState thread =
        new ThreadState(
            threadId,
            sessionId,
            null,
            headId,
            hash,
            name,
            threadId,
            yoloEnabledBy,
            ThreadKind.USER,
            null,
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    return thread;
  }

  private static ThreadState lockAndReplayIdleRoot(
      HarnessStore.Transaction tx, UUID sourceId, UUID targetId, UUID sessionId, String hash) {
    Stream.of(sourceId, targetId, sessionId)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .forEach(tx.threads()::lockTree);
    ThreadState existing = tx.threads().find(targetId).orElse(null);
    if (existing == null) {
      return null;
    }
    if (!hash.equals(existing.creationRequestHash()) || !sessionId.equals(existing.sessionId())) {
      throw idleRootIdReused();
    }
    tx.sessions().lockForKeyShare(existing.sessionId()).orElseThrow();
    return tx.threads().lock(targetId).orElseThrow();
  }

  private static DomainException idleRootIdReused() {
    return DomainException.conflict(
        HarnessConflictReason.THREAD_ID_REUSED.name(), "thread or fork session id already exists");
  }

  private static ThreadState lockIdleSource(HarnessStore.Transaction tx, UUID sourceId) {
    ThreadState source =
        tx.threads()
            .find(sourceId)
            .filter(t -> t.parentThreadId() == null && t.kind() == ThreadKind.USER)
            .orElseThrow(
                () -> DomainException.notFound("thread", "public source thread does not exist"));
    tx.sessions().lockForUpdate(source.sessionId()).orElseThrow();
    return source;
  }

  static Entry requireTurnEndCut(HarnessStore.Transaction tx, ThreadState source, UUID cutId) {
    return tx.entries()
        .find(cutId)
        .filter(
            cut ->
                cut.sessionId().equals(source.sessionId())
                    && cut.payload() instanceof TurnEndPayload)
        .filter(cut -> tx.entries().isAncestor(source.headEntryId(), cut.id()))
        .orElseThrow(
            () ->
                DomainException.conflict(
                    HarnessConflictReason.INVALID_TURN_END.name(),
                    "entry is not a turn end on the source path"));
  }
}
