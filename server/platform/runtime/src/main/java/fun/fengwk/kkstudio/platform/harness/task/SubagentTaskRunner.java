package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.TaskAppendReceipt;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfigProvider;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentTaskAcceptance;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskRequest;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 把 {@code task} 委派翻译为 Runtime 的原子「源命令 + join」接受。
 *
 * <p>本类只做两件事：用父调用的冻结快照校验委派权限（允许的 subagent、目标 settings），并把请求规范化成稳定的 join 身份（子 Thread UUID、请求
 * hash、命令幂等键）。深度/并发额度、父子归属复核、匹配与交付全部由 Runtime 在树锁内裁决，平台不持有第二套权威状态，也不写入自己的 task 表。
 *
 * <p>幂等由 join 的 {@code invocationId} 承担：入场与每次重试都先重读既有 join，命中且与本次请求一致时直接回放已接受的子身份，绝不重新构造命令
 * batch。这样并发重复调用（含目标 settings 期间变化）不会退化成「部分重放」错误，也不会因为重新物化默认 {@code maxTurns} 而改写原回执。
 *
 * <p>Runtime 的业务拒绝统一收敛为 {@link SubagentTaskRejectedException}（tool 得到明确失败而不是
 * NullPointerException）；Runtime 不可用时同样给出明确错误。
 */
public class SubagentTaskRunner implements SubagentRunner {

  private static final String CHILD_SESSION_NAMESPACE = "kk-studio/harness/subagent/session/";
  private static final String COMMAND_NAMESPACE_PREFIX = "kk-studio/harness/subagent/command/";
  private static final int ACCEPT_ATTEMPTS = 3;
  static final String INVALID_RESUME_THREAD_MESSAGE =
      "This subagent thread is no longer valid. Dispatch a new task without thread_id.";

  private final Supplier<HarnessRuntime> runtimeProvider;
  private final AgentTaskService agentTasks;
  private final SubagentTurnAdmission admission;
  private final SubagentConfigProvider configProvider;

  public SubagentTaskRunner(
      Supplier<HarnessRuntime> runtimeProvider,
      AgentTaskService agentTasks,
      SubagentTurnAdmission admission,
      SubagentConfigProvider configProvider) {
    this.runtimeProvider = Objects.requireNonNull(runtimeProvider, "runtimeProvider");
    this.agentTasks = Objects.requireNonNull(agentTasks, "agentTasks");
    this.admission = Objects.requireNonNull(admission, "admission");
    this.configProvider = Objects.requireNonNull(configProvider, "configProvider");
  }

  @Override
  public SubagentTaskAcceptance accept(SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    HarnessRuntime runtime = requireRuntime();
    UUID childThreadId = request.childThreadId();
    String requestHash = request.requestHash();
    SubagentTaskRequest original = request;
    SubagentTaskAcceptance existingJob = replay(runtime, request, childThreadId, requestHash);
    if (existingJob != null) {
      return existingJob;
    }
    UUID resumeAgentId = null;
    if (request.resumeThreadId() != null) {
      var append = runtime.findSubagentTaskAppend(request);
      if (append.isPresent()) {
        return appended(append.get());
      }
      runtime
          .findLatestChildJoin(childThreadId)
          .filter(join -> requestParent(original, join))
          .orElseThrow(() -> reject(INVALID_RESUME_THREAD_MESSAGE));
      resumeAgentId = resumeChildAgentId(runtime, request);
    }
    ParentInvocation parent = parentInvocation(runtime, request, resumeAgentId);
    if (request.resumeThreadId() != null) {
      admission.validate(
          parent.rootThreadId(),
          parent.identity(),
          parent.subagentAgentId(),
          parent.subagentName(),
          new TurnPreparation.Target(
              visibleSessionId(runtime, parent.rootThreadId()), childThreadId));
      var append = runtime.appendSubagentTask(original);
      if (append.isPresent()) {
        return appended(append.get());
      }
    }
    var prepared =
        admission.prepare(
            parent.rootThreadId(),
            parent.identity(),
            parent.subagentAgentId(),
            parent.subagentName(),
            new TurnPreparation.Target(
                visibleSessionId(runtime, parent.rootThreadId()), childThreadId));
    // 默认 maxTurns 是软预算默认值：一次接受内只物化一次，避免重试/回放改写既有 join 的预算。
    boolean local = "local".equals(prepared.selection().snapshot().driverId());
    if (local && request.maxTurns() != null) {
      throw reject(
          "max_turns does not apply to Local subagents: the platform cannot inject reminders during a native run; omit max_turns.");
    }
    Integer maxTurns =
        local
            ? null
            : request.maxTurns() != null
                ? request.maxTurns()
                : configProvider.subagentConfig().maxTurns();
    return submit(
        runtime, request, original, parent, prepared, childThreadId, requestHash, maxTurns);
  }

  private static boolean requestParent(SubagentTaskRequest request, ThreadJoin join) {
    return request.parentThreadId().equals(join.parentThreadId());
  }

  private static SubagentTaskAcceptance appended(TaskAppendReceipt receipt) {
    return new SubagentTaskAcceptance(
        receipt.sessionId(), receipt.threadId(), receipt.replayed(), receipt.jobId(), null, true);
  }

  /**
   * 接受循环：每轮先重读 join，再构造命令 batch 并原子提交。
   *
   * <p>重读使并发同 invocation 的重复调用稳定回放已接受结果；cursor 冲突（子线程被其他输入推进）用重新读取的快照重试。重试耗尽后仍以最终一次 join
   * 重读为准，只有确实不存在匹配 join 时才向上报 rejected。
   */
  private SubagentTaskAcceptance submit(
      HarnessRuntime runtime,
      SubagentTaskRequest request,
      SubagentTaskRequest original,
      ParentInvocation parent,
      SubagentTurnAdmission.Prepared prepared,
      UUID childThreadId,
      String requestHash,
      Integer maxTurns) {
    RuntimeException lastFailure = null;
    for (int attempt = 0; attempt < ACCEPT_ATTEMPTS; attempt++) {
      SubagentTaskAcceptance replayed = replay(runtime, request, childThreadId, requestHash);
      if (replayed != null) {
        return replayed;
      }
      try {
        if (original.resumeThreadId() != null) {
          var append = runtime.appendSubagentTask(original);
          if (append.isPresent()) {
            return appended(append.get());
          }
        }
        ThreadSnapshot child =
            request.resumeThreadId() == null ? null : requireChild(runtime, parent, childThreadId);
        AcceptedCommands accepted =
            admission.commit(
                parent.rootThreadId(),
                parent.identity(),
                prepared,
                (snapshot, preparation) ->
                    agentTasks
                        .submit(
                            task(
                                child,
                                request,
                                parent,
                                prepared,
                                snapshot,
                                preparation,
                                childThreadId,
                                requestHash,
                                maxTurns))
                        .accepted());
        return new SubagentTaskAcceptance(
            accepted.session().id(),
            accepted.thread().id(),
            accepted.replayed(),
            request.invocationId(),
            request.title() != null
                ? request.title()
                : runtime.findJoin(request.invocationId()).orElseThrow().title(),
            false);
      } catch (RuntimeException failure) {
        if (failure instanceof DomainException domain) {
          if (isMissingThread(domain)) {
            throw reject("subagent task parent thread no longer exists", domain);
          }
          if (domain.code() != DomainErrorCode.CONFLICT
              || Arrays.stream(HarnessConflictReason.values())
                  .noneMatch(reason -> reason.name().equals(domain.reason()))) {
            throw domain;
          }
        }
        // 并发胜者可能已经接受票据；先回放，但不能把任意失败当成可重试的游标冲突。
        SubagentTaskAcceptance concurrent;
        try {
          concurrent = replay(runtime, request, childThreadId, requestHash);
        } catch (RuntimeException replayFailure) {
          // 回放自身失败时保留提交失败，避免诊断只剩回放错误。
          replayFailure.addSuppressed(failure);
          throw replayFailure;
        }
        if (concurrent != null) {
          return concurrent;
        }
        boolean staleCursor =
            failure instanceof DomainException domain
                && domain.code() == DomainErrorCode.CONFLICT
                && HarnessConflictReason.STALE_COMMAND_CURSOR.name().equals(domain.reason());
        if (!staleCursor) {
          throw reject(message(failure), failure);
        }
        lastFailure = failure;
      }
    }
    SubagentTaskAcceptance replayed = replay(runtime, request, childThreadId, requestHash);
    if (replayed != null) {
      return replayed;
    }
    throw reject(message(lastFailure), lastFailure);
  }

  /** 既有 join 回放：只有父、目标子 Thread、请求 hash（含 agent/prompt/maxTurns 语义）与显式 maxTurns 全部一致才算同一次委派。 */
  private SubagentTaskAcceptance replay(
      HarnessRuntime runtime, SubagentTaskRequest request, UUID childThreadId, String requestHash) {
    ThreadJoin existing = runtime.findJoin(request.invocationId()).orElse(null);
    if (existing == null) {
      return null;
    }
    JoinDelivery expectedDelivery = JoinDelivery.NOTIFY_PARENT;
    if (!Objects.equals(existing.parentThreadId(), request.parentThreadId())
        || existing.delivery() != expectedDelivery
        || !existing.childThreadId().equals(childThreadId)
        || !existing.requestHash().equals(requestHash)
        || (request.title() != null && !existing.title().equals(request.title()))
        || !Objects.equals(existing.toolCallId(), request.toolCallId())
        || (request.maxTurns() != null && !request.maxTurns().equals(existing.maxTurns()))) {
      throw reject("subagent task invocation was already accepted for a different delegation");
    }
    return new SubagentTaskAcceptance(
        sessionIdOf(runtime, childThreadId),
        childThreadId,
        true,
        existing.invocationId(),
        existing.title(),
        false);
  }

  /**
   * 把委派翻译成 Agent 任务：新建时一次性携带 root settings、父关系与源 prompt；续接既有子 Thread 时只校验永久父关系后追加命令，忙碌子线程照常入队。
   *
   * <p>续接只追加一条 CUSTOM_MESSAGE；环境由执行根持有，新建与续接均不向子 Thread 写入环境。 batch 形状固定，同一次调用在任何重试 /
   * 并发顺序下都产生同一份命令指纹，Runtime 能精确识别为重放而不是「另一份委派」。
   */
  private AgentTaskRequest task(
      ThreadSnapshot child,
      SubagentTaskRequest request,
      ParentInvocation parent,
      SubagentTurnAdmission.Prepared prepared,
      AgentRuntime snapshot,
      String preparationJson,
      UUID childThreadId,
      String requestHash,
      Integer maxTurns) {
    BranchSettings settings = new BranchSettings(snapshot.agentId(), null);
    SubagentConfig config = parent.config();
    SpawnRequest.Budget budget =
        new SpawnRequest.Budget(
            maxTurns,
            config.maxDepth(),
            config.maxConcurrency(),
            config.maxTotalConcurrency() == 0 ? Integer.MAX_VALUE : config.maxTotalConcurrency());
    if (request.resumeThreadId() == null) {
      return new AgentTaskRequest(
          request.invocationId(),
          childThreadId,
          derive(request.invocationId(), CHILD_SESSION_NAMESPACE),
          settings,
          List.of(
              command(
                  request.invocationId(),
                  0,
                  new CustomMessageCommandPayload(AgentMessage.user(request.prompt())))),
          freeze(
              request,
              parent,
              prepared,
              snapshot,
              preparationJson,
              () -> admission.newThreadHead(childThreadId)),
          ThreadKind.SUBAGENT,
          parent.threadId(),
          parent.headEntryId(),
          null,
          false,
          budget,
          requestHash,
          request.title(),
          request.toolCallId());
    }
    Objects.requireNonNull(child, "continuation snapshot");
    List<ThreadCommandPayload> payloads =
        List.of(new CustomMessageCommandPayload(AgentMessage.user(request.prompt())));
    List<NewThreadCommand> commands = new ArrayList<>(payloads.size());
    for (int i = 0; i < payloads.size(); i++) {
      commands.add(command(request.invocationId(), i, payloads.get(i)));
    }
    return new AgentTaskRequest(
        request.invocationId(),
        childThreadId,
        null,
        settings,
        List.copyOf(commands),
        freeze(request, parent, prepared, snapshot, preparationJson, child.thread()::headEntryId),
        ThreadKind.SUBAGENT,
        parent.threadId(),
        parent.headEntryId(),
        new SpawnRequest.Continuation(
            child.thread().headEntryId(), child.thread().nextCommandSequence()),
        false,
        budget,
        requestHash,
        request.title(),
        request.toolCallId());
  }

  private static AcceptancePreflight freeze(
      SubagentTaskRequest request,
      ParentInvocation parent,
      SubagentTurnAdmission.Prepared prepared,
      AgentRuntime snapshot,
      String preparationJson,
      Supplier<UUID> acceptedHead) {
    return (session, commands, entries) -> {
      var delegationPath = new ArrayList<>(parent.identity().delegationPath());
      delegationPath.add(parent.identity().agent().agentId());
      var identity =
          new TurnIdentity(
              derive(request.invocationId(), "kk-studio/harness/subagent/turn/"),
              parent.identity().actorId(),
              parent.identity().spaceId(),
              snapshot.ref(),
              parent.identity().placement(),
              delegationPath,
              acceptedHead.get(),
              parent.identity().authorizationEpoch());
      var durable = new ArrayList<>(commands);
      var source = durable.getLast();
      durable.set(
          durable.size() - 1,
          source.withPayload(
              new UserMessageCommandPayload(
                  AgentMessage.user(request.prompt()),
                  identity,
                  null,
                  new BranchSettings(snapshot.agentId(), null),
                  preparationJson)));
      return List.copyOf(durable);
    };
  }

  /** 续接既有子 Thread 前做所属权前置校验，并返回子 Thread 当前执行的 Agent ID。 */
  private static UUID resumeChildAgentId(HarnessRuntime runtime, SubagentTaskRequest request) {
    ThreadSnapshot child;
    try {
      child = runtime.getThreadSnapshot(request.resumeThreadId());
    } catch (DomainException notFound) {
      if (!isMissingThread(notFound)) {
        throw notFound;
      }
      throw reject("subagent thread " + request.resumeThreadId() + " was not found", notFound);
    }
    if (!Objects.equals(request.parentThreadId(), child.thread().parentThreadId())) {
      throw reject(INVALID_RESUME_THREAD_MESSAGE);
    }
    var start = child.entryState().openTurnStartEntry();
    if (start == null) {
      start = child.entryState().referencedTurnStartEntry();
    }
    UUID actualAgentId = null;
    if (start != null
        && start.payload() instanceof TurnStartPayload turn
        && child.thread().id().equals(turn.ownerThreadId())
        && turn.identity() != null) {
      actualAgentId = turn.identity().agent().agentId();
    }
    if (actualAgentId == null) {
      for (var command : child.queuedCommands()) {
        if (command.payload() instanceof UserMessageCommandPayload message
            && message.identity() != null) {
          actualAgentId = message.identity().agent().agentId();
          break;
        }
      }
    }
    if (actualAgentId == null) {
      throw reject("subagent thread " + request.resumeThreadId() + " has no Agent identity");
    }
    return actualAgentId;
  }

  private static ThreadSnapshot requireChild(
      HarnessRuntime runtime, ParentInvocation parent, UUID childThreadId) {
    ThreadSnapshot child;
    try {
      child = runtime.getThreadSnapshot(childThreadId);
    } catch (DomainException notFound) {
      if (!isMissingThread(notFound)) {
        throw notFound;
      }
      throw reject("subagent thread " + childThreadId + " was not found", notFound);
    }
    if (!parent.threadId().equals(child.thread().parentThreadId())) {
      throw reject("subagent thread " + childThreadId + " does not belong to this parent");
    }
    return child;
  }

  /** 校验父调用仍是当前冻结的 tool invocation，并冻结其允许的 subagent 与 settings 事实。 */
  private ParentInvocation parentInvocation(
      HarnessRuntime runtime, SubagentTaskRequest request, UUID resumeAgentId) {
    ThreadSnapshot parent;
    try {
      parent = runtime.getThreadSnapshot(request.parentThreadId());
    } catch (DomainException notFound) {
      if (!isMissingThread(notFound)) {
        throw notFound;
      }
      throw reject("task invocation is no longer attached to its parent Thread context", notFound);
    }
    if (parent.toolSiblings().stream()
        .noneMatch(tool -> tool.id().equals(request.invocationId()))) {
      throw reject("task invocation is no longer attached to its parent Thread context");
    }
    TurnStartPayload turnStart =
        parent
            .entryState()
            .openTurnStart()
            .map(
                entry -> {
                  if (!(entry.payload() instanceof TurnStartPayload start)) {
                    throw reject("parent turn start is not a valid turn capability snapshot");
                  }
                  return start;
                })
            .orElseThrow(() -> reject("parent turn has no open turn capability snapshot"));
    TurnIdentity identity = turnStart.identity();
    if (identity == null) {
      throw reject("parent turn has no execution identity");
    }
    AgentRuntime parentRuntime;
    try {
      parentRuntime =
          admission.currentAgent(identity.agent().agentId(), identity.agent().ownerId());
    } catch (DomainException missing) {
      if (missing.code() == DomainErrorCode.NOT_FOUND && "agent".equals(missing.resource())) {
        throw reject("parent Agent is no longer available", missing);
      }
      throw missing;
    }
    List<AgentRuntime.SubagentRuntime> allowed =
        parentRuntime.subagents().stream()
            .filter(
                subagent ->
                    subagent.environmentId() == null
                        || (identity.placement() != null
                            && subagent
                                .environmentId()
                                .equals(identity.placement().environmentId())))
            .toList();
    List<SubagentBinding> bindings =
        allowed.stream()
            .map(
                subagent ->
                    new SubagentBinding(
                        subagent.name(),
                        subagent.description() == null ? "" : subagent.description()))
            .toList();
    AgentRuntime.SubagentRuntime target;
    if (resumeAgentId != null) {
      target =
          allowed.stream()
              .filter(subagent -> subagent.id().equals(resumeAgentId))
              .findFirst()
              .orElseThrow(
                  () ->
                      reject(
                          "subagent thread agent is not allowed; available: "
                              + availableNames(bindings)));
      if (request.subagentType() != null) {
        var named =
            allowed.stream()
                .filter(subagent -> subagent.name().equals(request.subagentType()))
                .findFirst()
                .orElseThrow(
                    () ->
                        reject(
                            "subagent_type \""
                                + request.subagentType()
                                + "\" is not allowed; available: "
                                + availableNames(bindings)));
        if (!named.id().equals(resumeAgentId)) {
          throw reject("cannot change the role of an existing subagent thread");
        }
      }
    } else {
      if (bindings.stream().noneMatch(binding -> binding.name().equals(request.subagentType()))) {
        boolean otherEnvironment =
            parentRuntime.subagents().stream()
                .anyMatch(
                    subagent ->
                        request.subagentType().equals(subagent.name())
                            && subagent.environmentId() != null
                            && (identity.placement() == null
                                || !identity
                                    .placement()
                                    .environmentId()
                                    .equals(subagent.environmentId())));
        throw reject(
            "subagent_type \""
                + request.subagentType()
                + "\" "
                + (otherEnvironment
                    ? "belongs to another environment and cannot run in this session"
                    : "is not allowed")
                + "; available: "
                + availableNames(bindings));
      }
      target =
          allowed.stream()
              .filter(subagent -> subagent.name().equals(request.subagentType()))
              .findFirst()
              .orElseThrow(() -> reject("requested subagent is not present in the current Agent"));
    }
    return new ParentInvocation(
        request.parentThreadId(),
        parent.thread().headEntryId(),
        parent.thread().rootThreadId(),
        identity,
        target.id(),
        target.name(),
        configProvider.subagentConfig());
  }

  private static UUID visibleSessionId(HarnessRuntime runtime, UUID rootThreadId) {
    try {
      return runtime.getThreadSnapshot(rootThreadId).thread().sessionId();
    } catch (DomainException notFound) {
      if (!isMissingThread(notFound)) {
        throw notFound;
      }
      throw reject("subagent task parent thread no longer exists", notFound);
    }
  }

  private static UUID sessionIdOf(HarnessRuntime runtime, UUID childThreadId) {
    try {
      return runtime.getThreadSnapshot(childThreadId).thread().sessionId();
    } catch (DomainException notFound) {
      if (!isMissingThread(notFound)) {
        throw notFound;
      }
      throw reject("subagent thread " + childThreadId + " was not found", notFound);
    }
  }

  private static boolean isMissingThread(DomainException error) {
    return error.code() == DomainErrorCode.NOT_FOUND && "thread".equals(error.resource());
  }

  /** 命令幂等键只由 invocationId 与固定槽位派生：同一次调用的任何重试都命中同一批命令。 */
  private static NewThreadCommand command(
      UUID invocationId, int index, ThreadCommandPayload payload) {
    return new NewThreadCommand(
        payload,
        derive(invocationId, COMMAND_NAMESPACE_PREFIX + index + "/"),
        ThreadCommandPayloadJsonCodec.requestHash(payload));
  }

  /** 由父 Tool invocation 稳定派生子身份：同一次调用重放得到同一 UUID。 */
  static UUID derive(UUID invocationId, String namespace) {
    return UUID.nameUUIDFromBytes((namespace + invocationId).getBytes(StandardCharsets.UTF_8));
  }

  private HarnessRuntime requireRuntime() {
    HarnessRuntime runtime = runtimeProvider.get();
    if (runtime == null) {
      throw reject("HarnessRuntime is not available");
    }
    return runtime;
  }

  private static String availableNames(List<SubagentBinding> bindings) {
    return bindings.stream()
        .map(SubagentBinding::name)
        .reduce((left, right) -> left + " / " + right)
        .orElse("none");
  }

  private static String message(Throwable failure) {
    if (failure == null) {
      return "subagent task was rejected without a cause";
    }
    String detail = failure.getMessage();
    return detail == null || detail.isBlank()
        ? "subagent task was rejected: " + failure.getClass().getSimpleName()
        : "subagent task was rejected: " + detail;
  }

  private static SubagentTaskRejectedException reject(String message) {
    return new SubagentTaskRejectedException(message);
  }

  private static SubagentTaskRejectedException reject(String message, Throwable cause) {
    return new SubagentTaskRejectedException(message, cause);
  }

  /** 校验并冻结的父调用上下文：允许的 subagent 已由调用方校验，这里冻结 settings 事实与当前额度参数。 */
  private record ParentInvocation(
      UUID threadId,
      UUID headEntryId,
      UUID rootThreadId,
      TurnIdentity identity,
      UUID subagentAgentId,
      String subagentName,
      SubagentConfig config) {}
}
