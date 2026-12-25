package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 子代理任务测试的共用构造器：通过 {@link HarnessRuntime#startSubagentTask} 建立子 Thread、源命令与 Join。 */
public final class SpawnTestSupport {

  public static final String HASH = "a".repeat(64);

  private SpawnTestSupport() {}

  /** 任务票据准入事实。 */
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
          JoinDelivery.NOTIFY_PARENT);
    }
  }

  /** 子任务初始输入。 */
  public record Child(UUID session, UUID thread, UUID parent, UserMessageCommandPayload payload) {}

  public static Child child(int session, int thread, UUID parent) {
    return new Child(
        TestIds.id(session),
        TestIds.id(thread),
        parent,
        new UserMessageCommandPayload(AgentMessage.user("prompt")));
  }

  public static UUID childThreadIdOf(UUID invocationId) {
    return UUID.nameUUIDFromBytes(
        ("kk-studio/harness/subagent/thread/" + invocationId).getBytes(StandardCharsets.UTF_8));
  }

  public static ThreadState acceptAndJoin(
      HarnessRuntime runtime,
      Child source,
      BranchSettings settings,
      Ticket ticket,
      AcceptancePreflight preflight) {
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            ticket.invocationId(),
            source.parent(),
            promptText(source.payload()),
            ticket.agent(),
            ticket.maxTurns(),
            null,
            "Agent execution",
            null);
    UUID parentHead =
        ticket.parentHeadEntryId() != null
            ? ticket.parentHeadEntryId()
            : runtime.findThreadState(source.parent()).orElseThrow().headEntryId();
    SubagentTaskStart start =
        new SubagentTaskStart(
            request,
            parentHead,
            settings.agentId(),
            ticket.maxTurns(),
            ticket.maxDepth(),
            ticket.maxConcurrentChildren(),
            ticket.maxConcurrentThreads(),
            thread -> {
              Session session = new Session(thread.sessionId(), "session", thread.createdAt());
              ThreadCommandPayload prepared =
                  preflight == null
                      ? source.payload()
                      : preflight.prepare(session, source.payload());
              UserMessageCommandPayload message = (UserMessageCommandPayload) prepared;
              var identity =
                  message.identity() != null
                      ? message.identity()
                      : TurnControlCommands.identity(
                          ticket.invocationId(), thread.id(), thread.headEntryId(), settings);
              return new UserMessageCommandPayload(
                  message.message(),
                  identity,
                  null,
                  message.settings() != null ? message.settings() : settings,
                  message.preparationJson());
            });
    SubagentTaskReceipt receipt = runtime.startSubagentTask(start);
    return runtime.findThreadState(receipt.threadId()).orElseThrow();
  }

  public static ThreadState acceptAndJoin(
      HarnessRuntime runtime, Child source, Ticket ticket, AcceptancePreflight preflight) {
    return acceptAndJoin(runtime, source, StoreTestSupport.branchSettings(), ticket, preflight);
  }

  private static String promptText(UserMessageCommandPayload payload) {
    for (var content : payload.message().contents()) {
      if (content instanceof TextMessageContent text && !text.text().isBlank()) {
        return text.text();
      }
    }
    return "task input";
  }
}
