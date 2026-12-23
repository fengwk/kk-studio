package fun.fengwk.kkstudio.platform.harness.http;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.execution.UnconfirmedExecution;
import fun.fengwk.kkstudio.harness.api.generation.FailureProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolFileMutationOrder;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.codec.HistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.codec.ToolApprovalJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;
import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActiveAssistantOutputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActiveToolDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessAssistantErrorDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessCancelledInputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionExitDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessGenerationFailureDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessStoppedThreadReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCommandDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/** Harness Runtime domain 事实到严格 HTTP DTO 的响应投影。 */
public final class HarnessRuntimeResponseMapper {

  private static final ThreadCommandPayloadJsonCodec COMMAND_PAYLOADS =
      new ThreadCommandPayloadJsonCodec();
  private static final ToolApprovalJsonCodec TOOL_APPROVALS = new ToolApprovalJsonCodec();
  private static final StrictJson JSON = StrictJson.standard();

  private HarnessRuntimeResponseMapper() {}

  /**
   * 映射一次事务内读出的执行树。节点顺序保持 Runtime 的 {@code createdAt} 再 UUID 序，不在此重排。
   *
   * <p>只取名称、当前模型、运行状态和当前路径计数；不序列化 Entry、Command 或 Tool 载荷。
   */
  public static List<HarnessThreadTreeNodeDTO> toThreadTreeDtos(
      List<ThreadTreeNode> nodes, Map<UUID, UUID> currentActorIds) {
    Objects.requireNonNull(nodes, "nodes");
    Objects.requireNonNull(currentActorIds, "currentActorIds");
    return mapAll(nodes, node -> toThreadTreeNodeDto(node, currentActorIds));
  }

  private static HarnessThreadTreeNodeDTO toThreadTreeNodeDto(
      ThreadTreeNode node, Map<UUID, UUID> currentActorIds) {
    Objects.requireNonNull(node, "node");
    HarnessThreadTreeNodeDTO dto = new HarnessThreadTreeNodeDTO();
    dto.setThreadId(node.thread().id().toString());
    dto.setHeadEntryId(node.thread().headEntryId().toString());
    dto.setVersion(node.thread().version());
    UUID currentActorId = currentActorIds.get(node.thread().id());
    dto.setCurrentActorId(currentActorId == null ? null : currentActorId.toString());
    dto.setKind(node.thread().kind());
    dto.setParentThreadId(
        node.thread().parentThreadId() == null ? null : node.thread().parentThreadId().toString());
    dto.setName(node.thread().name());
    dto.setAgentName(node.branchSettings().agentName());
    dto.setExecution(toExecutionSelectionDto(node.branchSettings().execution()));
    dto.setStatus(node.status());
    dto.setExecutionControl(node.thread().executionControl());
    dto.setTurnCount(node.metrics().turnCount());
    dto.setToolCallCount(node.metrics().toolCallCount());
    dto.setOutcome(node.outcome());
    dto.setUpdatedAt(node.thread().updatedAt());
    return dto;
  }

  /**
   * 映射一个一致的 Thread 快照；DTO 列表为不可变副本。
   *
   * <p>对外状态完全来自 {@link ThreadSnapshot#runtimeStatus()}：不注入委派/子树状态，Thread API 的结果只取决于该 Thread 自己的
   * durable 事实。
   */
  public static HarnessThreadDTO toThreadDto(ThreadSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    HarnessThreadDTO dto = new HarnessThreadDTO();
    dto.setThreadId(snapshot.thread().id().toString());
    dto.setParentThreadId(
        snapshot.thread().parentThreadId() == null
            ? null
            : snapshot.thread().parentThreadId().toString());
    dto.setName(snapshot.thread().name());
    dto.setSessionId(snapshot.thread().sessionId().toString());
    dto.setHeadEntryId(snapshot.thread().headEntryId().toString());
    dto.setRootThreadId(snapshot.thread().rootThreadId().toString());
    dto.setYoloEnabled(snapshot.thread().yoloEnabled());
    dto.setNextCommandSequence(snapshot.thread().nextCommandSequence());
    dto.setVersion(snapshot.thread().version());
    ThreadRuntimeStatus status = snapshot.runtimeStatus();
    dto.setStatus(status);
    dto.setExecutionControl(snapshot.thread().executionControl());
    dto.setBranchSettings(toBranchSettingsDto(snapshot.entryState().baseSettings()));
    dto.setCreatedAt(snapshot.thread().createdAt());
    dto.setUpdatedAt(snapshot.thread().updatedAt());
    return dto;
  }

  private static HarnessBranchSettingsDTO toBranchSettingsDto(BranchSettings settings) {
    Objects.requireNonNull(settings, "settings");
    HarnessBranchSettingsDTO dto = new HarnessBranchSettingsDTO();
    dto.setAgentName(settings.agentName());
    dto.setExecution(toExecutionSelectionDto(settings.execution()));
    return dto;
  }

  private static HarnessExecutionSelectionDTO toExecutionSelectionDto(
      ExecutionSelection selection) {
    Objects.requireNonNull(selection, "selection");
    HarnessExecutionSelectionDTO dto = new HarnessExecutionSelectionDTO();
    dto.setDriver(selection.driver());
    dto.setSettings(
        JSON.read(
            VisibleHistory.publicSelection(selection).settingsJson(),
            JsonNode.class,
            "execution.settings"));
    return dto;
  }

  /** Entry 投影；{@code usageCost} 是读取时按当前目录价现算的费用（不可计价时为 null），绝不进入 {@code payload}。 */
  public static HarnessSessionEntryDTO toEntryDto(Entry entry, HarnessUsageCostDTO usageCost) {
    Objects.requireNonNull(entry, "entry");
    HarnessSessionEntryDTO dto = new HarnessSessionEntryDTO();
    dto.setEntryId(entry.id().toString());
    dto.setSessionId(entry.sessionId().toString());
    dto.setParentEntryId(entry.parentEntryId() == null ? null : entry.parentEntryId().toString());
    dto.setEntryType(entry.payload().type());
    dto.setPayload(publicPayload(entry));
    dto.setCreatedAt(entry.createdAt());
    dto.setUsageCost(usageCost);
    return dto;
  }

  /**
   * TURN_START 的冻结身份不公开，只附带页面需要的两项：{@code turnId} 标识步骤所属的执行；{@code modelNames}
   * 把步骤元数据中的冻结模型身份对照到公开名称（含模型组成员）。
   */
  private static ObjectNode publicPayload(Entry entry) {
    ObjectNode payload = VisibleHistory.publicPayload(entry.payload());
    if (entry.payload() instanceof TurnStartPayload start
        && start.compaction() != null
        && start.compaction().childThreadId() != null) {
      ((ObjectNode) payload.path("compaction"))
          .put("childThreadId", start.compaction().childThreadId().toString());
    }
    if (entry.payload() instanceof TurnStartPayload start && start.identity() != null) {
      payload.put("turnId", start.identity().turnId().toString());
      JsonNode model =
          JSON.read(
                  start.identity().agent().effectiveParameters(),
                  JsonNode.class,
                  "agent.effectiveParameters")
              .path("model");
      ObjectNode names = payload.objectNode();
      putModelName(names, model.path("ownerId"), model.path("id"), model.path("name"));
      for (JsonNode member : model.path("members")) {
        putModelName(names, member.path("ownerId"), member.path("modelId"), member.path("name"));
      }
      if (!names.isEmpty()) {
        payload.set("modelNames", names);
      }
    }
    return payload;
  }

  private static void putModelName(ObjectNode names, JsonNode owner, JsonNode id, JsonNode name) {
    if (owner.isString() && id.isString() && name.isString()) {
      names.put(
          new FrozenModelIdentity(UUID.fromString(owner.asString()), UUID.fromString(id.asString()))
              .encode(),
          name.asString());
    }
  }

  static HarnessThreadCommandDTO toCommandDto(ThreadCommand command) {
    Objects.requireNonNull(command, "command");
    HarnessThreadCommandDTO dto = new HarnessThreadCommandDTO();
    dto.setThreadId(command.threadId().toString());
    dto.setSequence(command.sequence());
    dto.setType(command.type());
    dto.setState(command.state());
    dto.setIdempotencyKey(command.idempotencyKey().toString());
    var payload = COMMAND_PAYLOADS.encodeNode(command.payload());
    payload.remove("identity");
    payload.remove("appendToTurnId");
    dto.setPayload(payload);
    dto.setCancelledAt(command.cancelledAt());
    dto.setCreatedAt(command.createdAt());
    return dto;
  }

  static HarnessActiveAssistantOutputDTO toActiveAssistantOutputDto(
      GenerationProjection generation) {
    Objects.requireNonNull(generation, "generation");
    HarnessActiveAssistantOutputDTO dto = new HarnessActiveAssistantOutputDTO();
    dto.setGenerationId(generation.generationId().toString());
    dto.setTurnStartEntryId(generation.turnStartEntryId().toString());
    dto.setRequestHeadEntryId(generation.requestHeadEntryId().toString());
    dto.setStatus(generation.status());
    dto.setAttempt(generation.attempt());
    dto.setSequence(generation.sequence());
    dto.setContents(
        mapAll(
            generation.outputContents(),
            content -> {
              if (content instanceof ToolCallMessageContent call) {
                var tool =
                    generation.activeTools().stream()
                        .filter(t -> t.toolCallId().equals(call.toolCallId()))
                        .findFirst()
                        .orElseThrow();
                var active = new HarnessActiveToolDTO();
                active.setToolCallId(tool.toolCallId());
                active.setToolName(tool.toolName());
                active.setRendererKey(tool.rendererKey());
                active.setArgumentsJson(tool.argumentsJson());
                active.setStatus(tool.status());
                active.setResultText(tool.resultText());
                active.setDetailsJson(tool.detailsJson());
                var dtoContent = new HarnessAgentMessageContentDTO();
                dtoContent.setType(HarnessAgentMessageContentDTO.Type.TOOL);
                dtoContent.setTool(active);
                return dtoContent;
              }
              return toContentDto(content);
            }));
    if (generation.error() != null) {
      HarnessAssistantErrorDTO error = new HarnessAssistantErrorDTO();
      error.setCode(generation.error().code());
      error.setMessage(VisibleHistory.publicErrorMessage(generation.error().code()));
      dto.setError(error);
    }
    dto.setResultEntryId(
        generation.resultEntryId() == null ? null : generation.resultEntryId().toString());
    dto.setCreatedAt(generation.createdAt());
    dto.setUpdatedAt(generation.updatedAt());
    return dto;
  }

  private record ToolFileMutationGroup(UUID assistantEntryId, ToolFileMutationOrder.Key fileKey) {}

  private static List<ToolInvocationDTO> toToolInvocationDtos(List<ToolInvocation> invocations) {
    Map<ToolFileMutationGroup, TreeMap<Integer, ToolInvocation>> grouped = new HashMap<>();
    List<ToolFileMutationOrder.Key> fileKeys = new ArrayList<>(invocations.size());
    for (ToolInvocation invocation : invocations) {
      ToolFileMutationOrder.Key key = ToolFileMutationOrder.key(invocation).orElse(null);
      fileKeys.add(key);
      if (key != null) {
        grouped
            .computeIfAbsent(
                new ToolFileMutationGroup(invocation.assistantEntryId(), key),
                unused -> new TreeMap<>())
            .put(invocation.callIndex(), invocation);
      }
    }

    List<ToolInvocationDTO> dtos = new ArrayList<>(invocations.size());
    for (int index = 0; index < invocations.size(); index++) {
      ToolInvocation invocation = invocations.get(index);
      ToolInvocationDTO dto = toToolInvocationDto(invocation);
      ToolFileMutationOrder.Key key = fileKeys.get(index);
      if (key != null) {
        Map.Entry<Integer, ToolInvocation> previous =
            grouped
                .get(new ToolFileMutationGroup(invocation.assistantEntryId(), key))
                .lowerEntry(invocation.callIndex());
        if (previous != null) {
          dto.setQueuedBehindToolCallId(previous.getValue().call().id());
        }
      }
      dtos.add(dto);
    }
    return List.copyOf(dtos);
  }

  public static ToolInvocationDTO toToolInvocationDto(ToolInvocation invocation) {
    Objects.requireNonNull(invocation, "invocation");
    ToolInvocationDTO dto = new ToolInvocationDTO();
    dto.setId(invocation.id().toString());
    dto.setThreadId(invocation.threadId().toString());
    dto.setTurnStartEntryId(invocation.turnStartEntryId().toString());
    dto.setAssistantEntryId(invocation.assistantEntryId().toString());
    dto.setCallIndex(invocation.callIndex());
    dto.setStatus(invocation.status());
    dto.setAttempt(invocation.attempt());
    dto.setToolCallId(invocation.call().id());
    dto.setToolName(invocation.call().toolName());
    dto.setArgumentsJson(invocation.call().argumentsJson());
    ToolBinding binding = invocation.binding();
    if (binding == null) {
      dto.setRendererKey(HistoryPayloadMapper.UNBOUND_RENDERER_KEY);
    } else {
      dto.setRendererKey(binding.descriptor().rendererKey());
      // 环境身份平铺为 nullable canonical UUID 文本；不保留单字段 wrapper。
      dto.setEnvironmentId(
          binding.environmentId() == null ? null : binding.environmentId().toString());
    }
    dto.setApproval(
        invocation.approval() == null ? null : TOOL_APPROVALS.encodeNode(invocation.approval()));
    dto.setResult(
        invocation.result() == null ? null : ToolResultJsonCodec.encodeNode(invocation.result()));
    dto.setError(invocation.error() == null ? null : JSON.tree(invocation.error()));
    dto.setCreatedAt(invocation.createdAt());
    dto.setUpdatedAt(invocation.updatedAt());
    return dto;
  }

  /**
   * 映射一个一致的 Thread 快照；DTO 列表为不可变副本。
   *
   * <p>只投影本次返回的 Entry slice，并为这些 Entry 带上读取时费用。完整读取的 {@code baseEntryId} 为 null。
   */
  public static HarnessThreadSnapshotDTO toSnapshotDto(
      ThreadSnapshot snapshot, Map<UUID, HarnessUsageCostDTO> usageCosts) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(usageCosts, "usageCosts");
    HarnessThreadSnapshotDTO dto = new HarnessThreadSnapshotDTO();
    dto.setVersion(snapshot.thread().version());
    dto.setThread(toThreadDto(snapshot));
    dto.setBaseEntryId(
        snapshot.entrySlice().baseEntryId() == null
            ? null
            : snapshot.entrySlice().baseEntryId().toString());
    dto.setEntries(
        mapAll(
            snapshot.entrySlice().entries(),
            entry -> toEntryDto(entry, usageCosts.get(entry.id()))));
    dto.setQueuedCommands(
        mapAll(snapshot.queuedCommands(), HarnessRuntimeResponseMapper::toCommandDto));
    var turn = snapshot.activeIdentity();
    if (turn != null) {
      dto.setActiveTurnId(turn.turnId().toString());
      dto.setCurrentActorId(turn.actorId().toString());
    }
    GenerationProjection generation = snapshot.generation();
    dto.setActiveAssistantOutput(
        generation == null ? null : toActiveAssistantOutputDto(generation));
    dto.setToolInvocations(toToolInvocationDtos(snapshot.toolSiblings()));
    dto.setGenerationFailures(
        mapAll(
            snapshot.generationFailures(), failure -> toGenerationFailureDto(failure, generation)));
    dto.setJobs(mapAll(snapshot.jobs(), HarnessRuntimeResponseMapper::toJobDto));
    dto.setStopReceipts(toStopReceiptDtos(snapshot.stopReceipts()));
    dto.setUnconfirmedExecutions(
        mapAll(snapshot.unconfirmedExecutions(), HarnessRuntimeResponseMapper::toExecutionExitDto));
    return dto;
  }

  /** 映射独立压缩 advisory；可用时 disabledReason 显式为 null。 */
  public static HarnessManualCompactionDTO toManualCompactionDto(
      ManualCompactionAvailability availability) {
    Objects.requireNonNull(availability, "availability");
    HarnessManualCompactionDTO dto = new HarnessManualCompactionDTO();
    dto.setAvailable(availability.available());
    dto.setDisabledReason(availability.available() ? null : availability.disabledReason().name());
    return dto;
  }

  /** 映射手动压缩的提交结果，并使用提交后重新读取的当前 Thread snapshot 投影 Thread。 */
  public static HarnessThreadCompactResultDTO toCompactResultDto(
      CompactThreadResult result, ThreadSnapshot currentSnapshot) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(currentSnapshot, "currentSnapshot");
    requireSameThread(
        result.thread().id(),
        currentSnapshot,
        "compact result and current snapshot thread do not match");
    HarnessThreadCompactResultDTO dto = new HarnessThreadCompactResultDTO();
    dto.setThread(toThreadDto(currentSnapshot));
    dto.setTurnId(result.turnId().toString());
    dto.setTurnStartEntryId(result.turnStartEntryId().toString());
    dto.setChildThreadId(result.childThreadId() == null ? null : result.childThreadId().toString());
    return dto;
  }

  /**
   * 映射一次 Stop 结果及权威的 stop 后快照。
   *
   * <p>Stop 提交与回读分属两个事务：提交后的退出确认等并发写入可能继续推进同一 Thread 的 version，因此只要求快照属于同一 Thread
   * 且版本不倒退；回读到的更新快照就是返回给调用方的权威当前状态。
   */
  public static HarnessThreadStopResultDTO toStopResultDto(
      StopResult result, ThreadSnapshot postStopSnapshot) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(postStopSnapshot, "postStopSnapshot");
    requireSameThread(
        result.thread().id(), postStopSnapshot, "post-stop snapshot does not match Stop result");
    if (postStopSnapshot.thread().version() < result.thread().version()) {
      throw new IllegalArgumentException("post-stop snapshot is older than Stop result");
    }
    HarnessThreadStopResultDTO dto = new HarnessThreadStopResultDTO();
    dto.setStatus(
        result.replayed()
            ? HarnessThreadStopResultDTO.Status.REPLAYED
            : HarnessThreadStopResultDTO.Status.STOPPED);
    dto.setThread(toThreadDto(postStopSnapshot));
    dto.setStoppedThreads(toStopReceiptDtos(result.stoppedThreads()));
    return dto;
  }

  private static HarnessAgentMessageContentDTO toContentDto(AgentMessageContent content) {
    HarnessAgentMessageContentDTO contentDto = new HarnessAgentMessageContentDTO();
    switch (content) {
      case TextMessageContent text -> {
        contentDto.setType(HarnessAgentMessageContentDTO.Type.TEXT);
        contentDto.setText(text.text());
      }
      case ThinkingMessageContent thinking -> {
        contentDto.setType(HarnessAgentMessageContentDTO.Type.THINKING);
        contentDto.setText(thinking.text());
      }
      default -> throw new IllegalStateException(
          "unsupported public assistant output content: " + content.getClass().getName());
    }
    return contentDto;
  }

  private static HarnessGenerationFailureDTO toGenerationFailureDto(
      FailureProjection failure, GenerationProjection generation) {
    if (generation == null) {
      throw new IllegalStateException("failure projection requires a generation projection");
    }
    HarnessGenerationFailureDTO failureDto = new HarnessGenerationFailureDTO();
    failureDto.setGenerationId(generation.generationId().toString());
    failureDto.setTurnStartEntryId(generation.turnStartEntryId().toString());
    failureDto.setRequestHeadEntryId(generation.requestHeadEntryId().toString());
    failureDto.setAttempt(failure.attempt());
    failureDto.setSequence(failure.sequence());
    failureDto.setText(failure.text());
    failureDto.setThinking(failure.thinking());
    failureDto.setErrorCode(failure.errorCode());
    failureDto.setErrorMessage(VisibleHistory.publicErrorMessage(failure.errorCode()));
    failureDto.setFailedAt(failure.failedAt());
    failureDto.setRetryAt(failure.retryAt());
    return failureDto;
  }

  private static HarnessExecutionExitDTO toExecutionExitDto(UnconfirmedExecution summary) {
    HarnessExecutionExitDTO execution = new HarnessExecutionExitDTO();
    execution.setExecutionId(summary.executionId().toString());
    execution.setKind(summary.kind());
    execution.setRegisteredAt(summary.registeredAt());
    execution.setTurnId(summary.turnId() == null ? null : summary.turnId().toString());
    execution.setActorId(summary.actorId() == null ? null : summary.actorId().toString());
    execution.setExpectedVersion(summary.expectedVersion());
    return execution;
  }

  private static HarnessCancelledInputDTO toCancelledInputDto(CancelledThreadInput input) {
    HarnessCancelledInputDTO inputDto = new HarnessCancelledInputDTO();
    inputDto.setSequence(input.sequence());
    inputDto.setIdempotencyKey(input.idempotencyKey().toString());
    inputDto.setType(input.payload().type());
    var payload = COMMAND_PAYLOADS.encodeNode(input.payload());
    payload.remove("identity");
    payload.remove("appendToTurnId");
    inputDto.setPayload(payload);
    return inputDto;
  }

  /** 列表映射的唯一入口：保留源顺序、不可变副本与逐项 null 拒绝语义。 */
  private static <T, R> List<R> mapAll(List<T> source, Function<T, R> mapper) {
    List<R> mapped = new ArrayList<>(source.size());
    for (T element : source) {
      mapped.add(mapper.apply(element));
    }
    return List.copyOf(mapped);
  }

  /** 写后回读的唯一一致性判定：结果与当前快照必须指向同一 Thread。 */
  private static void requireSameThread(
      UUID expectedThreadId, ThreadSnapshot snapshot, String message) {
    if (!expectedThreadId.equals(snapshot.thread().id())) {
      throw new IllegalArgumentException(message);
    }
  }

  /** 映射 Stop 的聚合回执集合；只投影可恢复人工输入，不把 CUSTOM_MESSAGE / NOTIFICATION 当作草稿。 */
  private static List<HarnessStoppedThreadReceiptDTO> toStopReceiptDtos(
      List<StoppedThreadReceipt> receipts) {
    Objects.requireNonNull(receipts, "receipts");
    return mapAll(receipts, HarnessRuntimeResponseMapper::toStopReceiptDto);
  }

  private static HarnessStoppedThreadReceiptDTO toStopReceiptDto(StoppedThreadReceipt receipt) {
    Objects.requireNonNull(receipt, "receipt");
    HarnessStoppedThreadReceiptDTO dto = new HarnessStoppedThreadReceiptDTO();
    dto.setThreadId(receipt.threadId().toString());
    dto.setStopRequestId(receipt.stopRequestId().toString());
    dto.setStoppedTurnEndEntryId(
        receipt.stoppedTurnEndEntryId() == null
            ? null
            : receipt.stoppedTurnEndEntryId().toString());
    dto.setCancelledCommandCount(receipt.cancelledCommandCount());
    dto.setCancelledInputs(
        mapAll(receipt.cancelledInputs(), HarnessRuntimeResponseMapper::toCancelledInputDto));
    return dto;
  }

  private static HarnessJobDTO toJobDto(JobView job) {
    var dto = new HarnessJobDTO();
    dto.setJobId(job.jobId());
    dto.setKind(job.kind());
    dto.setStatus(job.status());
    dto.setTitle(job.title());
    dto.setToolCallId(job.toolCallId());
    dto.setAgent(job.agent());
    dto.setModel(job.model());
    dto.setActivity(job.activity());
    dto.setWaitingJobs(job.waitingJobs());
    dto.setTurns(job.turns());
    dto.setToolCalls(job.toolCalls());
    dto.setStartedAt(job.startedAt());
    dto.setDeadlineAt(job.deadlineAt());
    dto.setStoppable(job.stoppable());
    dto.setChildThreadId(job.childThreadId() == null ? null : job.childThreadId().toString());
    return dto;
  }
}
