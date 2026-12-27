package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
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
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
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
  private final TurnPreparation turnPreparation;
  private final SubagentConfigProvider configProvider;

  public SubagentTaskRunner(
      Supplier<HarnessRuntime> runtimeProvider,
      SubagentTurnAdmission admission,
      TurnPreparation turnPreparation,
      SubagentConfigProvider configProvider) {
    this.runtimeProvider = Objects.requireNonNull(runtimeProvider, "runtimeProvider");
    this.admission = Objects.requireNonNull(admission, "admission");
    this.turnPreparation = Objects.requireNonNull(turnPreparation, "turnPreparation");
    this.configProvider = Objects.requireNonNull(configProvider, "configProvider");
  }

  @Override
  public SubagentTaskReceipt accept(SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    HarnessRuntime runtime = runtimeProvider.get();

    var existing = runtime.findSubagentTask(request);
    if (existing.isPresent()) {
      return existing.get();
    }

    RunningToolCall call =
        runtime
            .findRunningToolCall(request.invocationId())
            .orElseThrow(
                () -> reject("task invocation is no longer attached to its parent Thread context"));
    UUID parentThreadId = request.parentThreadId();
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

    AgentRuntime.SubagentRuntime target = resolveTarget(request, identity, resumeAgentId);
    SubagentConfig config = configProvider.subagentConfig();
    int maxConcurrentGlobal =
        config.maxTotalConcurrency() == 0 ? Integer.MAX_VALUE : config.maxTotalConcurrency();

    UUID rootSessionId =
        runtime
            .findThreadSessionId(rootThreadId)
            .orElseThrow(() -> reject("subagent task parent thread no longer exists"));
    TurnPreparation.Target turnTarget =
        new TurnPreparation.Target(rootSessionId, request.childThreadId());

    var selected =
        admission.withSelection(
            rootThreadId,
            identity,
            target.id(),
            turnTarget,
            selection ->
                new SelectedTask(
                    selection,
                    request.resumeThreadId() == null
                        ? Optional.empty()
                        : runtime.appendSubagentTask(request)));
    if (selected.appended().isPresent()) {
      return selected.appended().get();
    }

    var prepared = turnPreparation.prepare(selected.selection());
    boolean local = "local".equals(selected.selection().agent().driverId());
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
                    input(request, identity, snapshot, preparationJson))));
  }

  private record SelectedTask(
      TurnPreparation.Selection selection, Optional<SubagentTaskReceipt> appended) {}

  private static BiFunction<ThreadState, Long, UserMessageCommandPayload> input(
      SubagentTaskRequest request,
      TurnIdentity parentIdentity,
      AgentRuntime snapshot,
      String preparationJson) {
    List<UUID> delegationPath = new ArrayList<>(parentIdentity.delegationPath());
    delegationPath.add(parentIdentity.agent().agentId());
    return (thread, authorizationEpoch) ->
        new UserMessageCommandPayload(
            AgentMessage.user(request.prompt()),
            new TurnIdentity(
                turnId(request.invocationId()),
                parentIdentity.actorId(),
                parentIdentity.spaceId(),
                AgentRuntimeAdapter.ref(snapshot),
                parentIdentity.placement(),
                delegationPath,
                thread.headEntryId(),
                authorizationEpoch),
            null,
            new BranchSettings(snapshot.agentId(), null),
            preparationJson);
  }

  private AgentRuntime.SubagentRuntime resolveTarget(
      SubagentTaskRequest request, TurnIdentity identity, UUID resumeAgentId) {
    AgentRuntime parentRuntime = currentAgent(identity);
    List<AgentRuntime.SubagentRuntime> allowed =
        parentRuntime.subagents().stream()
            .filter(subagent -> AgentTools.eligibleSubagent(subagent, identity.placement()))
            .toList();

    if (resumeAgentId != null) {
      AgentRuntime.SubagentRuntime target =
          allowed.stream()
              .filter(subagent -> subagent.id().equals(resumeAgentId))
              .findFirst()
              .orElseThrow(
                  () ->
                      reject(
                          "subagent thread agent is not allowed; available: "
                              + availableNames(allowed)));
      if (request.subagentType() != null) {
        AgentRuntime.SubagentRuntime named =
            findByName(allowed, request.subagentType())
                .orElseThrow(
                    () ->
                        reject(
                            "subagent_type \""
                                + request.subagentType()
                                + "\" is not allowed; available: "
                                + availableNames(allowed)));
        if (!named.id().equals(resumeAgentId)) {
          throw reject("cannot change the role of an existing subagent thread");
        }
      }
      return target;
    }

    var named = findByName(allowed, request.subagentType());
    if (named.isPresent()) {
      return named.get();
    }
    boolean otherEnvironment =
        findByName(parentRuntime.subagents(), request.subagentType()).isPresent();
    throw reject(
        "subagent_type \""
            + request.subagentType()
            + "\" "
            + (otherEnvironment
                ? "belongs to another environment and cannot run in this session"
                : "is not allowed")
            + "; available: "
            + availableNames(allowed));
  }

  private static Optional<AgentRuntime.SubagentRuntime> findByName(
      List<AgentRuntime.SubagentRuntime> subagents, String name) {
    return subagents.stream().filter(subagent -> subagent.name().equals(name)).findFirst();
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

  private static String availableNames(List<AgentRuntime.SubagentRuntime> allowed) {
    return allowed.stream()
        .map(AgentRuntime.SubagentRuntime::name)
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
}
