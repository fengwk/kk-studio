package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.RunningToolCall;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfigProvider;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 把 {@code task} 委派翻译为 {@link HarnessRuntime#startSubagentTask} 的原子准入。
 *
 * <p>Runner 只校验发起委派的调用仍在 RUNNING、续用 Thread 的当前 Agent 与委派权限，并在提交前通过 {@link SubagentTurnAdmission}
 * 复核委派授权；深度/并发额度、父子归属与重放全部由 Runtime 在锁内裁决。
 */
public class SubagentTaskRunner implements SubagentRunner {

  static final String INVALID_RESUME_THREAD_MESSAGE =
      "This subagent thread is no longer valid. Dispatch a new task without thread_id.";

  private final Supplier<HarnessRuntime> runtimeProvider;
  private final SubagentTurnAdmission admission;
  private final SubagentConfigProvider configProvider;

  public SubagentTaskRunner(
      Supplier<HarnessRuntime> runtimeProvider,
      SubagentTurnAdmission admission,
      SubagentConfigProvider configProvider) {
    this.runtimeProvider = Objects.requireNonNull(runtimeProvider, "runtimeProvider");
    this.admission = Objects.requireNonNull(admission, "admission");
    this.configProvider = Objects.requireNonNull(configProvider, "configProvider");
  }

  @Override
  public SubagentTaskReceipt accept(SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    HarnessRuntime runtime = requireRuntime();

    var existing = runtime.findSubagentTask(request);
    if (existing.isPresent()) {
      return existing.get();
    }

    RunningToolCall call =
        runtime
            .findRunningToolCall(request.invocationId())
            .filter(candidate -> request.parentThreadId().equals(candidate.threadId()))
            .orElseThrow(
                () -> reject("task invocation is no longer attached to its parent Thread context"));
    UUID parentThreadId = call.threadId();
    UUID rootThreadId = call.rootThreadId();
    UUID parentHeadEntryId = call.headEntryId();
    TurnIdentity identity = call.identity();

    UUID resumeAgentId = null;
    if (request.resumeThreadId() != null) {
      resumeAgentId =
          runtime
              .findSubagentBranchAgentId(request.resumeThreadId(), parentThreadId)
              .orElseThrow(() -> reject(INVALID_RESUME_THREAD_MESSAGE));
    }

    SubagentRuntimeTarget target = resolveTarget(request, identity, resumeAgentId);
    SubagentConfig config = configProvider.subagentConfig();
    int maxConcurrentGlobal =
        config.maxTotalConcurrency() == 0 ? Integer.MAX_VALUE : config.maxTotalConcurrency();

    UUID rootSessionId =
        runtime
            .findThreadSessionId(rootThreadId)
            .orElseThrow(() -> reject("subagent task parent thread no longer exists"));
    TurnPreparation.Target turnTarget =
        new TurnPreparation.Target(rootSessionId, request.childThreadId());

    if (request.resumeThreadId() != null) {
      admission.validate(rootThreadId, identity, target.agentId(), target.name(), turnTarget);
      var appendStart =
          new SubagentTaskStart(
              request,
              parentHeadEntryId,
              target.agentId(),
              null,
              config.maxDepth(),
              config.maxConcurrency(),
              maxConcurrentGlobal,
              thread -> new UserMessageCommandPayload(AgentMessage.user(request.prompt())));
      var appended = runtime.appendSubagentTask(appendStart);
      if (appended.isPresent()) {
        return appended.get();
      }
    }

    var prepared =
        admission.prepare(rootThreadId, identity, target.agentId(), target.name(), turnTarget);
    boolean local = "local".equals(prepared.selection().snapshot().driverId());
    if (local && request.maxTurns() != null) {
      throw reject(
          "max_turns does not apply to Local subagents: the platform cannot inject reminders during a native run; omit max_turns.");
    }
    Integer maxTurns =
        local ? null : request.maxTurns() != null ? request.maxTurns() : config.maxTurns();

    return admission.commit(
        rootThreadId,
        identity,
        prepared,
        (snapshot, preparationJson) ->
            runtime.startSubagentTask(
                new SubagentTaskStart(
                    request,
                    parentHeadEntryId,
                    snapshot.agentId(),
                    maxTurns,
                    config.maxDepth(),
                    config.maxConcurrency(),
                    maxConcurrentGlobal,
                    input(
                        request, identity, snapshot.ref(), snapshot.agentId(), preparationJson))));
  }

  private static Function<ThreadState, UserMessageCommandPayload> input(
      SubagentTaskRequest request,
      TurnIdentity parentIdentity,
      TurnIdentity.AgentRef targetAgent,
      UUID branchAgentId,
      String preparationJson) {
    List<UUID> delegationPath = new ArrayList<>(parentIdentity.delegationPath());
    delegationPath.add(parentIdentity.agent().agentId());
    return thread ->
        new UserMessageCommandPayload(
            AgentMessage.user(request.prompt()),
            new TurnIdentity(
                turnId(request.invocationId()),
                parentIdentity.actorId(),
                parentIdentity.spaceId(),
                targetAgent,
                parentIdentity.placement(),
                delegationPath,
                thread.headEntryId(),
                parentIdentity.authorizationEpoch()),
            null,
            branchAgentId == null ? null : new BranchSettings(branchAgentId, null),
            preparationJson);
  }

  private SubagentRuntimeTarget resolveTarget(
      SubagentTaskRequest request, TurnIdentity identity, UUID resumeAgentId) {
    AgentRuntime parentRuntime = currentAgent(identity);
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
    return new SubagentRuntimeTarget(target.id(), target.name());
  }

  private AgentRuntime currentAgent(TurnIdentity identity) {
    try {
      return admission.currentAgent(identity.agent().agentId(), identity.agent().ownerId());
    } catch (DomainException missing) {
      if (missing.code() == DomainErrorCode.NOT_FOUND && "agent".equals(missing.resource())) {
        throw reject("parent Agent is no longer available", missing);
      }
      throw missing;
    }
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

  private static UUID turnId(UUID invocationId) {
    return UUID.nameUUIDFromBytes(
        ("kk-studio/harness/subagent/turn/" + invocationId).getBytes(StandardCharsets.UTF_8));
  }

  private static SubagentTaskRejectedException reject(String message) {
    return new SubagentTaskRejectedException(message);
  }

  private static SubagentTaskRejectedException reject(String message, Throwable cause) {
    return new SubagentTaskRejectedException(message, cause);
  }

  private record SubagentRuntimeTarget(UUID agentId, String name) {}
}
