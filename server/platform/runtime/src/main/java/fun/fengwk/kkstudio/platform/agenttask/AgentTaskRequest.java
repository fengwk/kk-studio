package fun.fengwk.kkstudio.platform.agenttask;

import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次 Agent 任务的提交请求：创建（或续用）Thread、接受一条输入并登记结果票据。
 *
 * <p>身份由调用方预分配以保证幂等：新建需要 {@code sessionId} 与 {@code threadId}；续用既有 Thread 时 {@code sessionId} 为
 * null、{@code continuation} 给出精确 cursor。{@code ticketId} 是票据身份，{@code requestHash} 是其请求指纹。有父 Thread
 * 的任务（子代理）通知父 Thread 并计入并发额度，必须给出父 head 作为准入 cursor；无父任务只冻结回执供调用方观察。
 *
 * @param preflight 同事务内的命令物化端口，只对全新输入调用
 * @param kind 创建来源，不能是 {@link ThreadKind#USER}（用户会话经 submitTurn 接受）
 */
public record AgentTaskRequest(
    UUID ticketId,
    UUID threadId,
    UUID sessionId,
    BranchSettings settings,
    NewThreadCommand command,
    AcceptancePreflight preflight,
    ThreadKind kind,
    UUID parentThreadId,
    UUID expectedParentHeadEntryId,
    SpawnRequest.Continuation continuation,
    SpawnRequest.Budget budget,
    String requestHash,
    String title,
    String toolCallId) {

  public AgentTaskRequest {
    Objects.requireNonNull(ticketId, "ticketId");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(command, "command");
    Objects.requireNonNull(preflight, "preflight");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(budget, "budget");
    Objects.requireNonNull(requestHash, "requestHash");
  }
}
