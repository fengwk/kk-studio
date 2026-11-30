package fun.fengwk.kkstudio.platform.interaction;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.ToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;

import java.util.Objects;

/**
 * 人工交互（问卷回答与工具审批）的统一事务写入口。写入前校验目标 Thread 存在，Runtime 写回来源 invocation 本身。
 *
 * <p>人工回答与审批先落盘 durable 事实并登记 Work；后续是否派发外部调用由消费 Work 的执行流程按当前状态与授权判定，本服务不代其判定。
 */
@Service
public class InteractionService {

  private final InteractionRootResolver rootResolver;
  private final ResourceAccess resourceAccess;

  /** 创建统一交互写入口。 */
  public InteractionService(
      ObjectProvider<HarnessRuntime> runtimes, ResourceAccess resourceAccess) {
    this.rootResolver = new InteractionRootResolver(runtimes);
    this.resourceAccess = Objects.requireNonNull(resourceAccess, "resourceAccess");
  }

  /**
   * 在单一物理事务内接受（或精确 replay）一次人工输入提交。
   *
   * <p>产品层级锁先于 Runtime 的 Session/Thread 锁获取；拒绝与冲突语义全部由 {@link HarnessRuntime#submitToolInput}
   * 决定，本入口只补齐产品 owner 的外层串行化。
   */
  @Transactional
  public ToolInputAcceptance submitInput(
      StudioPrincipal principal, ToolInputSubmissionCommand command) {
    Objects.requireNonNull(principal, "principal");
    Objects.requireNonNull(command, "command");
    resourceAccess.lockThread(principal, command.threadId());
    rootResolver.requireRootId(command.threadId());
    ToolInputSubmissionCommand authenticatedCommand =
        new ToolInputSubmissionCommand(
            command.threadId(),
            command.toolInvocationId(),
            command.submissionId(),
            principal.userId().toString(),
            command.declined(),
            command.answers());
    return requireRuntime().submitToolInput(authenticatedCommand);
  }

  /**
   * 在单一物理事务内决策一次必需的 Tool approval。
   *
   * <p>Runtime 在当前事务中完成审批决策；后续外部派发由消费 Work 的执行流程按当前状态与授权判定。
   */
  @Transactional
  public ToolInvocation decideApproval(StudioPrincipal principal, ToolApprovalCommand command) {
    Objects.requireNonNull(principal, "principal");
    Objects.requireNonNull(command, "command");
    resourceAccess.lockThread(principal, command.threadId());
    rootResolver.requireRootId(command.threadId());
    ToolApprovalCommand authenticatedCommand =
        new ToolApprovalCommand(
            command.threadId(),
            command.toolInvocationId(),
            command.decision(),
            command.decisionId(),
            principal.userId().toString(),
            command.reason());
    return requireRuntime().decideToolApproval(authenticatedCommand);
  }

  private HarnessRuntime requireRuntime() {
    return rootResolver.requireRuntime();
  }
}
