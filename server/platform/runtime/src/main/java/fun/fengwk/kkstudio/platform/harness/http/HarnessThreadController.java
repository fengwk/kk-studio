package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionAbandonDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobCancelDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelsDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.interaction.InteractionService;

import java.util.List;
import java.util.Objects;

/**
 * 基于根 {@link HarnessRuntime} 控制/查询平面的 Thread API。
 *
 * <p>直接返回资源并显式使用 200/202；类型化 runtime 拒绝由统一 advice 翻译：未找到 {@literal ->} 404、业务冲突 {@literal ->} 409。
 * 认证、实际资源权限与请求格式是硬边界，业务规则由对应业务工作流显式编排。
 */
@RestController
@RequestMapping("/api/harness/threads")
public class HarnessThreadController {

  private final HarnessThreadService threadService;
  private final InteractionService interactionService;

  public HarnessThreadController(
      HarnessThreadService threadService, InteractionService interactionService) {
    this.threadService = Objects.requireNonNull(threadService, "threadService");
    this.interactionService = Objects.requireNonNull(interactionService, "interactionService");
  }

  /**
   * 查询目标 Thread 所属执行树的根与全部 SUBAGENT 后代；排除内部 COMPACTION 节点。
   *
   * <p>纯查询，不创建 Command / Entry / Work，也不触碰 version。目标为 COMPACTION 时按不可公开资源返回 404。
   */
  @GetMapping("/{threadId}/tree")
  public List<HarnessThreadTreeNodeDTO> getTree(
      @PathVariable("threadId") String threadIdText, StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    return threadService.getTree(principal, threadId);
  }

  /**
   * 查询一个一致性的 Thread 快照（单事务）。
   *
   * <p>{@code afterEntryId} 为空时返回完整历史。canonical 祖先游标只返回其后的 Entry，费用只投影这次返回的 slice。当前 Thread、
   * 队列、输出、工具与退出事实始终完整。不计算压缩 advisory。
   */
  @GetMapping("/{threadId}")
  public HarnessThreadSnapshotDTO getSnapshot(
      @PathVariable("threadId") String threadIdText,
      @RequestParam(name = "afterEntryId", required = false) String afterEntryIdText,
      StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    Long afterEntryId =
        afterEntryIdText == null
            ? null
            : HarnessRuntimeRequestMapper.parseId(afterEntryIdText, "afterEntryId");
    return threadService.getSnapshot(principal, threadId, afterEntryId);
  }

  /**
   * Lists the native Local subagents of the Thread's session; an entry exists once it has content.
   */
  @GetMapping("/{threadId}/local-subagents")
  public List<LocalSubagentDTO> getLocalSubagents(
      @PathVariable("threadId") String threadIdText, StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    return threadService.getLocalSubagents(principal, threadId);
  }

  /** Reads one subagent's work; {@code afterRevision} limits it to later changes. */
  @GetMapping("/{threadId}/local-subagents/content")
  public LocalSubagentContentDTO getLocalSubagentContent(
      @PathVariable("threadId") String threadIdText,
      @RequestParam(name = "runId") String runIdText,
      @RequestParam(name = "subagentId") String subagentId,
      @RequestParam(name = "afterRevision", defaultValue = "0") long afterRevision,
      StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    Long runId = HarnessRuntimeRequestMapper.parseId(runIdText, "runId");
    return threadService.getLocalSubagentContent(
        principal, threadId, runId, subagentId, afterRevision);
  }

  @GetMapping("/{threadId}/local-models")
  public HarnessLocalModelsDTO getLocalModels(
      @PathVariable("threadId") String threadIdText,
      @RequestParam(name = "agentId") String agentIdText,
      StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    Long agentId = HarnessRuntimeRequestMapper.parseId(agentIdText, "agentId");
    return threadService.getLocalModels(principal, threadId, agentId);
  }

  /**
   * 按需查询手动压缩可用性。
   *
   * <p>调用现有完整压缩判断，保留真实 token 阈值、ownership 和模型判断。结果是瞬时 advisory，不是 compact 提交许可或 ETag。
   */
  @GetMapping("/{threadId}/compaction-availability")
  public HarnessManualCompactionDTO getCompactionAvailability(
      @PathVariable("threadId") String threadIdText, StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    return threadService.getCompactionAvailability(principal, threadId);
  }

  /**
   * 显式放弃一个具体执行代次的退出确认；只解除收敛阻塞，不冒充物理退出或取消执行。
   *
   * <p>请求形状先严格校验；认证与资源读取边界与快照查询一致，不额外限制为执行根，否则 H1 子任务将永久没有放弃出口。首次放弃要求 STOPPED 与 expectedVersion
   * 精确匹配，重复放弃或已真实确认是安全 replay。
   */
  @PostMapping("/{threadId}/executions/{executionId}/abandon")
  public HarnessThreadSnapshotDTO abandonExecution(
      @PathVariable("threadId") String threadIdText,
      @PathVariable("executionId") String executionIdText,
      @RequestBody HarnessExecutionAbandonDTO request,
      StudioPrincipal principal) {
    HarnessRuntimeRequestMapper.AbandonExecutionTarget target =
        HarnessRuntimeRequestMapper.toAbandonExecutionTarget(
            threadIdText, executionIdText, request);
    return threadService.abandonExecution(
        principal, target.threadId(), target.executionId(), target.expectedVersion());
  }

  /**
   * 独立准入手动压缩：空闲请求按 head CAS，活跃请求绑定明确 controlId；返回 202 Accepted。
   *
   * <p>压缩会产生 Turn / model invocation / 后续 work；身份与执行授权只从认证和当前服务端状态解析。
   */
  @PostMapping("/{threadId}/compact")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public HarnessThreadCompactResultDTO compact(
      @PathVariable("threadId") String threadIdText,
      @RequestBody HarnessThreadCompactDTO request,
      StudioPrincipal principal) {
    var target = HarnessRuntimeRequestMapper.toManualCompactionTarget(threadIdText, request);
    return threadService.compact(principal, target);
  }

  /**
   * 直接更新 Thread YOLO policy：相同值 no-op 成功，值变化时 version 精确 +1，不与完整 Thread version 做 CAS；不创建
   * Command/Entry/Work、不唤醒 processors。返回权威当前 Thread（与 stop 一致）。
   *
   * <p>请求形状先经 {@link HarnessRuntimeRequestMapper} 严格校验（非 规范正十进制字符串 -&gt; 400）；缺失 Thread 由 {@link
   * HarnessRuntime} 翻译为 404。业务默认策略由对应业务工作流显式维护。
   */
  @PutMapping("/{threadId}/yolo")
  public HarnessThreadDTO updateYolo(
      @PathVariable("threadId") String threadIdText,
      @RequestBody HarnessThreadYoloUpdateDTO request,
      StudioPrincipal principal) {
    SetThreadYoloCommand command =
        HarnessRuntimeRequestMapper.toSetThreadYoloCommand(threadIdText, request);
    Long controlId = HarnessRuntimeRequestMapper.toTurnYoloControlId(request);
    return threadService.updateYolo(principal, command, controlId);
  }

  @PostMapping("/{threadId}/jobs/{jobId}/cancel")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancelJob(
      @PathVariable("threadId") String threadIdText,
      @PathVariable String jobId,
      @RequestBody HarnessJobCancelDTO request,
      StudioPrincipal principal) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    threadService.cancelJob(
        principal,
        threadId,
        HarnessRuntimeRequestMapper.toJobCancelSource(request),
        jobId,
        HarnessRuntimeRequestMapper.toJobCancelControlId(request));
  }

  /** 停止当前 Thread 与完整后代，返回聚合回执（stopRequestId + version CAS 幂等）。 */
  @PostMapping("/{threadId}/stop")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public HarnessThreadStopResultDTO stop(
      @PathVariable("threadId") String threadIdText,
      @RequestBody HarnessThreadStopDTO request,
      StudioPrincipal principal) {
    TurnStopCommand command =
        HarnessRuntimeRequestMapper.toTurnStopCommand(threadIdText, request, principal.userId());
    return threadService.stop(principal, command);
  }

  /**
   * 决定一次 Tool approval（decisionId 幂等；冲突 decision 409）。
   *
   * <p>操作者只取自服务端认证上下文；请求形状与资源归属照常校验。
   */
  @PutMapping("/{threadId}/tool-invocations/{toolInvocationId}/approval")
  public ToolInvocationDTO decideApproval(
      @PathVariable("threadId") String threadIdText,
      @PathVariable("toolInvocationId") String toolInvocationIdText,
      @RequestBody HarnessToolApprovalDTO request,
      StudioPrincipal principal) {
    return HarnessRuntimeResponseMapper.toToolInvocationDto(
        interactionService.decideApproval(
            principal,
            HarnessRuntimeRequestMapper.toTurnToolApprovalCommand(
                threadIdText, toolInvocationIdText, request, principal.userId())));
  }
}
