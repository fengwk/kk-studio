package fun.fengwk.kkstudio.platform.interaction;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;

import java.util.Objects;
import java.util.UUID;

/**
 * 人工交互（问卷回答与工具审批）的统一事务写入口。先在事务外解析目标 turn，再于 READ_COMMITTED 写事务内锁定 Chat Space 授权后调用 Runtime。
 *
 * <p>人工回答与审批先落盘 durable 事实并登记 Work；后续是否派发外部调用由消费 Work 的执行流程按当前状态与授权判定，本服务不代其判定。
 */
@Service
public class InteractionService {

  private final InteractionRootResolver rootResolver;
  private final HarnessTurnAuthorization turnAuthorization;
  private final TransactionTemplate lockingTransactions;

  /** 创建统一交互写入口。 */
  public InteractionService(
      ObjectProvider<HarnessRuntime> runtimes,
      HarnessTurnAuthorization turnAuthorization,
      PlatformTransactionManager transactionManager) {
    this.rootResolver = new InteractionRootResolver(runtimes);
    this.turnAuthorization = Objects.requireNonNull(turnAuthorization, "turnAuthorization");
    this.lockingTransactions = new TransactionTemplate(transactionManager);
    lockingTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /**
   * 在单一物理事务内接受（或精确 replay）一次人工输入提交。
   *
   * <p>Chat Space 授权锁先于 Runtime 的 Session/Thread 锁获取；拒绝与冲突语义由 {@link
   * HarnessRuntime#submitTurnToolInput} 决定。
   */
  public ToolInputAcceptance submitInput(
      StudioPrincipal principal, TurnToolInputSubmissionCommand command) {
    Objects.requireNonNull(principal, "principal");
    Objects.requireNonNull(command, "command");
    UUID rootThreadId = rootResolver.requireRootId(command.threadId());
    TurnIdentity target = turnIdentity(command.threadId(), command.turnId());
    return lockingTransactions.execute(
        status -> {
          turnAuthorization.lockActive(principal.userId(), rootThreadId, target);
          TurnToolInputSubmissionCommand authenticatedCommand =
              new TurnToolInputSubmissionCommand(
                  command.threadId(),
                  principal.userId(),
                  command.turnId(),
                  command.questionId(),
                  command.submissionId(),
                  principal.userId().toString(),
                  command.declined(),
                  command.answers());
          return requireRuntime().submitTurnToolInput(authenticatedCommand);
        });
  }

  /**
   * 在单一物理事务内决策一次必需的 Tool approval。
   *
   * <p>授权事实先锁定，Runtime 在当前事务中完成审批决策；后续外部派发由消费 Work 的执行流程按当前状态与授权判定。
   */
  public ToolInvocation decideApproval(StudioPrincipal principal, TurnToolApprovalCommand command) {
    Objects.requireNonNull(principal, "principal");
    Objects.requireNonNull(command, "command");
    ToolApprovalCommand approval = command.approval();
    UUID rootThreadId = rootResolver.requireRootId(approval.threadId());
    TurnIdentity target = turnIdentity(approval.threadId(), command.turnId());
    return lockingTransactions.execute(
        status -> {
          turnAuthorization.lockActive(principal.userId(), rootThreadId, target);
          ToolApprovalCommand authenticatedApproval =
              new ToolApprovalCommand(
                  approval.threadId(),
                  approval.toolInvocationId(),
                  approval.decision(),
                  approval.decisionId(),
                  principal.userId().toString(),
                  approval.reason());
          return requireRuntime()
              .decideTurnToolApproval(
                  new TurnToolApprovalCommand(
                      principal.userId(), command.turnId(), authenticatedApproval));
        });
  }

  private TurnIdentity turnIdentity(UUID threadId, UUID turnId) {
    TurnIdentity active =
        requireRuntime()
            .findActiveTurn(threadId)
            .filter(identity -> identity.turnId().equals(turnId))
            .orElse(null);
    if (active != null) {
      return active;
    }
    return requireRuntime().getThreadHistory(threadId).path().entries().stream()
        .filter(entry -> entry.payload() instanceof TurnStartPayload)
        .map(entry -> (TurnStartPayload) entry.payload())
        .filter(start -> start.ownerThreadId().equals(threadId))
        .map(TurnStartPayload::identity)
        .filter(Objects::nonNull)
        .filter(identity -> identity.turnId().equals(turnId))
        .findFirst()
        .orElseThrow(
            () ->
                DomainException.conflict(
                    "TURN_TARGET_INACTIVE", "turn is not active or available for replay"));
  }

  private HarnessRuntime requireRuntime() {
    return rootResolver.requireRuntime();
  }
}
