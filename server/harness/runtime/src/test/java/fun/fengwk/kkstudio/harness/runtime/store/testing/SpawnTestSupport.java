package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.util.List;
import java.util.UUID;

/**
 * spawn 相关测试的共用构造器：把「源命令 + 票据」的紧凑写法翻译成 {@link SpawnRequest}，让测试聚焦票据语义而不是请求样板。
 *
 * <p>{@link Ticket} 只携带票据准入所需的事实；交付方式决定其余派生：{@code NOTIFY_PARENT} 计入额度并携带父 head，{@code
 * SETTLE_OWNER_TURN} 与 {@code RECEIPT_ONLY} 都不计额度。
 */
public final class SpawnTestSupport {

  public static final String HASH = "a".repeat(64);

  private SpawnTestSupport() {}

  /** 票据事实。 */
  public record Ticket(
      UUID invocationId,
      UUID parentThreadId,
      UUID parentHeadEntryId,
      String requestHash,
      String agent,
      Integer maxTurns,
      int maxDepth,
      int maxConcurrentChildren,
      int maxConcurrentThreads,
      JoinDelivery delivery) {

    /** task 票据：有父则通知父，无父则只留回执。 */
    public static Ticket task(
        UUID invocationId,
        UUID parent,
        UUID head,
        String hash,
        String agent,
        Integer maxTurns,
        int maxDepth,
        int maxChildren,
        int maxThreads) {
      return new Ticket(
          invocationId,
          parent,
          head,
          hash,
          agent,
          maxTurns,
          maxDepth,
          maxChildren,
          maxThreads,
          parent == null ? JoinDelivery.RECEIPT_ONLY : JoinDelivery.NOTIFY_PARENT);
    }

    /** 压缩类票据：结算父 Thread 的开放 Turn，不计额度。 */
    public static Ticket settle(UUID invocationId, UUID parent, String hash, String agent) {
      return new Ticket(
          invocationId,
          parent,
          null,
          hash,
          agent,
          null,
          Integer.MAX_VALUE,
          Integer.MAX_VALUE,
          Integer.MAX_VALUE,
          JoinDelivery.SETTLE_OWNER_TURN);
    }

    UUID parent() {
      return parentThreadId;
    }
  }

  /** 新建子 Thread 的来源。 */
  public record Child(UUID session, UUID thread, UUID parent, List<NewThreadCommand> commands) {}

  public static Child child(int session, int thread, UUID parent) {
    return new Child(
        TestIds.id(session),
        TestIds.id(thread),
        parent,
        List.of(
            new NewThreadCommand(
                new UserMessageCommandPayload(AgentMessage.user("prompt")),
                TestIds.id(session + 1000),
                ThreadCommandPayloadJsonCodec.requestHash(
                    new UserMessageCommandPayload(AgentMessage.user("prompt"))))));
  }

  private static BranchSettings defaultSettings() {
    return StoreTestSupport.branchSettings();
  }

  public static ThreadState acceptAndJoin(
      HarnessRuntime runtime,
      Child source,
      BranchSettings settings,
      Ticket ticket,
      AcceptancePreflight preflight) {
    return runtime.spawn(
        request(
            source.thread(), source.session(), settings, source.commands(), null, false, ticket),
        (session, commands, copied) ->
            preflight.prepare(session, commands, copied).stream()
                .map(
                    command -> {
                      ThreadCommandPayload payload = command.payload();
                      if (payload instanceof UserMessageCommandPayload message
                          && message.identity() == null) {
                        return new NewThreadCommand(
                            new UserMessageCommandPayload(
                                message.message(),
                                TurnControlCommands.identity(
                                    command.idempotencyKey(),
                                    source.thread(),
                                    source.thread(),
                                    settings),
                                null,
                                null,
                                null),
                            command.idempotencyKey(),
                            command.requestHash());
                      }
                      return command;
                    })
                .toList());
  }

  public static ThreadState acceptAndJoin(
      HarnessRuntime runtime, Child source, Ticket ticket, AcceptancePreflight preflight) {
    return acceptAndJoin(runtime, source, defaultSettings(), ticket, preflight);
  }

  /** Accepts a ticketed input on an existing Thread through spawn continuation. */
  public static ThreadState acceptAndJoin(
      HarnessRuntime runtime,
      UUID threadId,
      List<NewThreadCommand> commands,
      SpawnRequest.Continuation continuation,
      Ticket ticket,
      AcceptancePreflight preflight) {
    return runtime.spawn(
        request(threadId, null, defaultSettings(), commands, continuation, false, ticket),
        preflight);
  }

  public static SpawnRequest request(
      UUID threadId,
      UUID sessionId,
      BranchSettings settings,
      List<NewThreadCommand> commands,
      SpawnRequest.Continuation continuation,
      boolean yoloEnabled,
      Ticket ticket) {
    boolean subagent = ticket.delivery() == JoinDelivery.NOTIFY_PARENT;
    return new SpawnRequest(
        threadId,
        sessionId,
        settings,
        commands,
        ticket.parentThreadId(),
        subagent ? ticket.parentHeadEntryId() : null,
        continuation,
        yoloEnabled,
        ThreadConstraints.NONE,
        ticket.delivery() == JoinDelivery.SETTLE_OWNER_TURN
            ? ThreadKind.COMPACTION
            : subagent ? ThreadKind.SUBAGENT : ThreadKind.PLUGIN_TASK,
        ticket.delivery(),
        new SpawnRequest.Budget(
            ticket.maxTurns(),
            ticket.maxDepth(),
            ticket.maxConcurrentChildren(),
            ticket.maxConcurrentThreads()),
        ticket.invocationId(),
        ticket.requestHash(),
        "Agent execution",
        null);
  }
}
