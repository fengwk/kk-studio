package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** SpawnRequest 准入门槛：身份、交付、额度、单条命令、continuation cursor 与 budget 上限。 */
class SpawnRequestTest {

  private static final String HASH = "0123456789abcdef".repeat(4);
  private static final UUID THREAD = id(1);
  private static final UUID SESSION = id(2);
  private static final UUID PARENT = id(3);
  private static final UUID HEAD = id(4);
  private static final UUID TICKET = id(5);
  private static final BranchSettings SETTINGS =
      new BranchSettings(
          UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
          new ExecutionSelection("fake", "{}"));

  @Test
  void acceptsNewRootChildSettleAndContinuationTickets() {
    NewThreadCommand rootCommand = command(10, "root");
    SpawnRequest root =
        request(
            SESSION,
            null,
            null,
            null,
            ThreadKind.PLUGIN_TASK,
            JoinDelivery.RECEIPT_ONLY,
            new SpawnRequest.Budget(10, 4, 8, 16),
            rootCommand,
            HASH);

    assertEquals(THREAD, root.threadId());
    assertEquals(SESSION, root.sessionId());
    assertEquals(SETTINGS, root.settings());
    assertEquals(rootCommand, root.command());
    assertNull(root.parentThreadId());
    assertNull(root.expectedParentHeadEntryId());
    assertNull(root.continuation());
    assertEquals(ThreadConstraints.NONE, root.constraints());
    assertEquals(ThreadKind.PLUGIN_TASK, root.kind());
    assertEquals(JoinDelivery.RECEIPT_ONLY, root.delivery());
    assertEquals(10, root.budget().maxTurns());
    assertEquals(TICKET, root.ticketId());
    assertEquals(HASH, root.requestHash());

    for (ThreadKind trigger : ThreadKind.values()) {
      if (trigger == ThreadKind.USER) {
        continue;
      }
      SpawnRequest ticket =
          request(
              SESSION,
              null,
              null,
              null,
              trigger,
              JoinDelivery.RECEIPT_ONLY,
              SpawnRequest.Budget.unlimited(),
              command(11, "trigger"),
              HASH);
      assertEquals(trigger, ticket.kind());
    }

    SpawnRequest child =
        request(
            SESSION,
            null,
            PARENT,
            HEAD,
            ThreadKind.SUBAGENT,
            JoinDelivery.NOTIFY_PARENT,
            new SpawnRequest.Budget(5, 3, 2, 4),
            command(12, "child"),
            HASH);
    assertEquals(PARENT, child.parentThreadId());
    assertEquals(HEAD, child.expectedParentHeadEntryId());

    SpawnRequest settle =
        request(
            SESSION,
            null,
            PARENT,
            null,
            ThreadKind.COMPACTION,
            JoinDelivery.SETTLE_OWNER_TURN,
            SpawnRequest.Budget.unlimited(),
            command(13, "compact"),
            HASH);
    assertEquals(JoinDelivery.SETTLE_OWNER_TURN, settle.delivery());

    SpawnRequest continued =
        request(
            null,
            new SpawnRequest.Continuation(HEAD, 1),
            PARENT,
            HEAD,
            ThreadKind.PLUGIN_TASK,
            JoinDelivery.NOTIFY_PARENT,
            SpawnRequest.Budget.unlimited(),
            command(14, "more"),
            HASH);
    assertEquals(HEAD, continued.continuation().expectedHeadEntryId());
    assertEquals(1, continued.continuation().expectedNextCommandSequence());
  }

  @Test
  void acceptsSameSessionCompactionBranchAndRejectsOtherKinds() {
    SpawnRequest request =
        new SpawnRequest(
            THREAD,
            SESSION,
            SETTINGS,
            command(15, "instruction"),
            PARENT,
            null,
            null,
            new ThreadConstraints(128, false),
            ThreadKind.COMPACTION,
            JoinDelivery.SETTLE_OWNER_TURN,
            SpawnRequest.Budget.unlimited(),
            TICKET,
            HASH,
            new SpawnRequest.SameSessionBranch(HEAD),
            "Agent execution",
            null);

    assertEquals(HEAD, request.sameSessionBranch().startEntryId());
    assertEquals(SESSION, request.sessionId());
    assertEquals(PARENT, request.parentThreadId());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SpawnRequest(
                THREAD,
                SESSION,
                SETTINGS,
                command(16, "instruction"),
                PARENT,
                null,
                null,
                new ThreadConstraints(128, false),
                ThreadKind.SUBAGENT,
                JoinDelivery.SETTLE_OWNER_TURN,
                SpawnRequest.Budget.unlimited(),
                TICKET,
                HASH,
                new SpawnRequest.SameSessionBranch(HEAD),
                "Agent execution",
                null));
  }

  @Test
  void rejectsUserTrigger() {
    // 用户创建的 Thread 只能走 submitTurn；spawn 不接受 USER 来源。
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                request(
                    SESSION,
                    null,
                    null,
                    null,
                    ThreadKind.USER,
                    JoinDelivery.RECEIPT_ONLY,
                    SpawnRequest.Budget.unlimited(),
                    command(20, "user"),
                    HASH));
    assertEquals("user-created threads are accepted via submitTurn", error.getMessage());
  }

  @Test
  void requiresCommandAndValidRequestHash() {
    assertThrows(
        NullPointerException.class,
        () ->
            request(
                SESSION,
                null,
                null,
                null,
                ThreadKind.PLUGIN_TASK,
                JoinDelivery.RECEIPT_ONLY,
                SpawnRequest.Budget.unlimited(),
                null,
                HASH));
    assertThrows(
        NullPointerException.class,
        () ->
            request(
                SESSION,
                null,
                null,
                null,
                ThreadKind.PLUGIN_TASK,
                JoinDelivery.RECEIPT_ONLY,
                SpawnRequest.Budget.unlimited(),
                command(21, "hash"),
                null));
    for (String hash :
        new String[] {"A".repeat(64), "a".repeat(63), "a".repeat(65), "g".repeat(64)}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              request(
                  SESSION,
                  null,
                  null,
                  null,
                  ThreadKind.PLUGIN_TASK,
                  JoinDelivery.RECEIPT_ONLY,
                  SpawnRequest.Budget.unlimited(),
                  command(21, "hash"),
                  hash));
    }
  }

  @Test
  void requiresExactlyOneOfSessionAndContinuation() {
    assertThrows(
        IllegalArgumentException.class,
        () -> newRootRequest(null, null, command(30, "missing-session")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            newRootRequest(
                SESSION, new SpawnRequest.Continuation(HEAD, 1), command(31, "ambiguous")));
  }

  @Test
  void enforcesDeliveryParentAndHeadConsistency() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                PARENT,
                null,
                ThreadKind.PLUGIN_TASK,
                JoinDelivery.RECEIPT_ONLY,
                SpawnRequest.Budget.unlimited(),
                command(40, "receipt-with-parent"),
                HASH));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                null,
                null,
                ThreadKind.COMPACTION,
                JoinDelivery.SETTLE_OWNER_TURN,
                SpawnRequest.Budget.unlimited(),
                command(41, "settle-without-parent"),
                HASH));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                null,
                null,
                ThreadKind.SUBAGENT,
                JoinDelivery.NOTIFY_PARENT,
                SpawnRequest.Budget.unlimited(),
                command(42, "notify-without-parent"),
                HASH));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                PARENT,
                null,
                ThreadKind.SUBAGENT,
                JoinDelivery.NOTIFY_PARENT,
                SpawnRequest.Budget.unlimited(),
                command(43, "notify-without-head"),
                HASH));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                PARENT,
                null,
                ThreadKind.SUBAGENT,
                JoinDelivery.NOTIFY_PARENT,
                SpawnRequest.Budget.unlimited(),
                command(46, "sync-without-head"),
                HASH));
    SpawnRequest synchronous =
        request(
            SESSION,
            null,
            PARENT,
            HEAD,
            ThreadKind.SUBAGENT,
            JoinDelivery.NOTIFY_PARENT,
            SpawnRequest.Budget.unlimited(),
            command(47, "sync-with-head"),
            HASH);
    assertEquals(HEAD, synchronous.expectedParentHeadEntryId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                PARENT,
                HEAD,
                ThreadKind.COMPACTION,
                JoinDelivery.SETTLE_OWNER_TURN,
                SpawnRequest.Budget.unlimited(),
                command(44, "settle-with-head"),
                HASH));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            request(
                SESSION,
                null,
                null,
                HEAD,
                ThreadKind.PLUGIN_TASK,
                JoinDelivery.RECEIPT_ONLY,
                SpawnRequest.Budget.unlimited(),
                command(45, "receipt-with-head"),
                HASH));
  }

  @Test
  void continuationRequiresHeadAndPositiveNextSequence() {
    assertThrows(NullPointerException.class, () -> new SpawnRequest.Continuation(null, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Continuation(HEAD, 0));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Continuation(HEAD, -1));

    SpawnRequest.Continuation continuation = new SpawnRequest.Continuation(HEAD, 7);
    assertEquals(HEAD, continuation.expectedHeadEntryId());
    assertEquals(7, continuation.expectedNextCommandSequence());
  }

  @Test
  void budgetRejectsNonPositiveMaxTurnsAndAdmissionLimits() {
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(0, 1, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(-1, 1, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, 0, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, -1, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, 1, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, 1, -1, 1));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, 1, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new SpawnRequest.Budget(null, 1, 1, -1));
  }

  @Test
  void budgetKeepsNormalLimitsAndRepresentsUnlimited() {
    SpawnRequest.Budget budget = new SpawnRequest.Budget(10, 3, 2, 5);
    assertEquals(10, budget.maxTurns());
    assertEquals(3, budget.maxDepth());
    assertEquals(2, budget.maxConcurrentChildren());
    assertEquals(5, budget.maxConcurrentThreads());

    SpawnRequest.Budget unlimited = SpawnRequest.Budget.unlimited();
    assertNull(unlimited.maxTurns());
    assertEquals(Integer.MAX_VALUE, unlimited.maxDepth());
    assertEquals(Integer.MAX_VALUE, unlimited.maxConcurrentChildren());
    assertEquals(Integer.MAX_VALUE, unlimited.maxConcurrentThreads());
  }

  private static SpawnRequest newRootRequest(
      UUID sessionId, SpawnRequest.Continuation continuation, NewThreadCommand command) {
    return request(
        sessionId,
        continuation,
        null,
        null,
        ThreadKind.PLUGIN_TASK,
        JoinDelivery.RECEIPT_ONLY,
        SpawnRequest.Budget.unlimited(),
        command,
        HASH);
  }

  private static SpawnRequest request(
      UUID sessionId,
      SpawnRequest.Continuation continuation,
      UUID parentThreadId,
      UUID expectedParentHeadEntryId,
      ThreadKind trigger,
      JoinDelivery delivery,
      SpawnRequest.Budget budget,
      NewThreadCommand command,
      String requestHash) {
    return new SpawnRequest(
        THREAD,
        sessionId,
        SETTINGS,
        command,
        parentThreadId,
        expectedParentHeadEntryId,
        continuation,
        ThreadConstraints.NONE,
        trigger,
        delivery,
        budget,
        TICKET,
        requestHash,
        "Agent execution",
        null);
  }

  private static NewThreadCommand command(long key, String text) {
    return new NewThreadCommand(
        new UserMessageCommandPayload(AgentMessage.user(text)), id(key), HASH);
  }
}
