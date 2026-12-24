package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.Names;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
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
        ThreadCreationRequestHash.forIdleRoot(
            sourceThreadId,
            turnEndEntryId,
            Objects.requireNonNull(sessionId, "sessionId"),
            threadId,
            name);
    var replay =
        ThreadCreations.lockAndReplayIdleRoot(tx, sourceThreadId, threadId, sessionId, hash);
    if (replay != null) {
      return replay;
    }
    if (tx.sessions().find(sessionId).isPresent()) {
      throw ThreadCreations.idleRootIdReused();
    }
    var source = ThreadCreations.lockIdleSource(tx, sourceThreadId);
    Entry cut = ThreadCreations.requireTurnEndCut(tx, source, turnEndEntryId);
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
      throw ThreadCreations.idleRootIdReused();
    }
    // The placement foreign key is checked immediately. Product locks precede this call.
    insertPlacement.accept(sessionId);
    UUID root = tx.nextId();
    tx.entries().insert(new Entry(root, sessionId, null, new RootPayload(settings), now));
    UUID head = initialHead.apply(root, now);
    return ThreadCreations.insertIdleRoot(
        tx, sessionId, threadId, head, Names.rootThreadName(), hash, null, now);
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
        ThreadCreations.requireTurnEndCut(
            tx, source, expectedHeadEntryId == null ? turnEndEntryId : expectedHeadEntryId);
    if (tx.threads().listBySession(source.sessionId()).stream()
        .anyMatch(t -> t.parentThreadId() == null && t.name().equals(name))) {
      throw conflict(HarnessConflictReason.THREAD_NAME_CONFLICT, "thread name already exists");
    }
    long authorizationEpoch = tx.freezeAuthorizationEpoch();
    var thread =
        ThreadCreations.insertIdleRoot(
            tx, source.sessionId(), threadId, cut.id(), name, hash, null, tx.now());
    return TurnAdmission.submitFirst(
        tx, thread, firstTurn.at(threadId, cut.id()), preflight, drivers, authorizationEpoch);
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
    return TurnAdmission.receipt(thread, command, (UserMessageCommandPayload) command.payload());
  }

  private static DomainException conflict(HarnessConflictReason reason, String detail) {
    return DomainException.conflict(reason.name(), detail);
  }
}
