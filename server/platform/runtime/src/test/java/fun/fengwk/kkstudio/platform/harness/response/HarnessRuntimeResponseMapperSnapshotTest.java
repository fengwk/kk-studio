package fun.fengwk.kkstudio.platform.harness.response;

import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.NOW;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.environmentToolBinding;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.fileMutationInvocation;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.generation;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.id;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.idText;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.modelSnapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.snapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.toolSnapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.withToolSiblings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.generation.FailureProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.codec.ToolApprovalJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActiveAssistantOutputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCommandDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;
import fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class HarnessRuntimeResponseMapperSnapshotTest {

  @Test
  void mapsDriverJobsFromSnapshotWithoutReevaluatingActivity() {
    var base = HarnessRuntimeTestFixtures.idleSnapshot();
    var job =
        new JobView(
            "native-job",
            JobKind.SHELL,
            JobStatus.RUNNING,
            "build",
            "call",
            "claude",
            "compiling",
            null,
            2,
            3,
            null,
            NOW,
            NOW.plusSeconds(60),
            null,
            true,
            JobSource.NATIVE);
    var child = id(97);
    var subagentJob =
        new JobView(
            idText(96),
            JobKind.SUBAGENT,
            JobStatus.RUNNING,
            "review",
            "subagent-call",
            null,
            null,
            null,
            1,
            0,
            child,
            NOW,
            null,
            null,
            true,
            JobSource.KK);
    var snapshot =
        new ThreadSnapshot(
            base.thread(),
            base.entryState(),
            base.entrySlice(),
            base.queuedCommands(),
            base.generation(),
            base.toolSiblings(),
            base.stopReceipts(),
            base.unconfirmedExecutions(),
            ThreadRuntimeStatus.WAITING,
            null,
            List.of(job, subagentJob));
    var childAgent = id(98);
    var dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
            snapshot,
            Map.of(),
            new HarnessResponseCatalog.Lookup(
                Map.of(childAgent, "reviewer"),
                Map.of(),
                Map.of(child, childAgent),
                Map.of(
                    new BranchSettings(childAgent, null),
                    new HarnessResponseCatalog.BranchView(
                        "builtin", "Current Model", "default", null, 128000)),
                driver -> Set.of()));
    assertEquals(ThreadRuntimeStatus.WAITING, dto.getThread().getStatus());
    var mapped = dto.getJobs().getFirst();
    assertEquals(job.source(), mapped.getSource());
    assertEquals(job.jobId(), mapped.getJobId());
    assertEquals(job.kind(), mapped.getKind());
    assertEquals(job.status(), mapped.getStatus());
    assertEquals(job.title(), mapped.getTitle());
    assertEquals(job.toolCallId(), mapped.getToolCallId());
    assertEquals("claude", mapped.getModel());
    assertNull(mapped.getAgent());
    assertEquals(job.activity(), mapped.getActivity());
    assertEquals(job.turns(), mapped.getTurns());
    assertEquals(job.toolCalls(), mapped.getToolCalls());
    assertNull(mapped.getChildThreadId());
    assertEquals(job.startedAt(), mapped.getStartedAt());
    assertEquals(job.deadlineAt(), mapped.getDeadlineAt());
    assertTrue(mapped.isStoppable());
    var mappedSubagent = dto.getJobs().getLast();
    assertEquals(subagentJob.source(), mappedSubagent.getSource());
    assertEquals(subagentJob.jobId(), mappedSubagent.getJobId());
    assertEquals(child.toString(), mappedSubagent.getChildThreadId());
    assertEquals("reviewer", mappedSubagent.getAgent());
    assertEquals("Current Model", mappedSubagent.getModel());
  }

  @Test
  void excludesPrivateMessageDetailsFromOrdinaryEntryProjection() {
    Entry userEntry =
        new Entry(
            id(80),
            id(81),
            id(79),
            new MessagePayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("request"))),
                null,
                null),
            NOW);
    Entry assistantEntry =
        new Entry(
            id(82),
            id(81),
            id(80),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null),
            NOW);

    var userProjection =
        HarnessRuntimeResponseMapper.toEntryDto(
            userEntry, null, HarnessResponseCatalog.Lookup.empty());
    var assistantProjection =
        HarnessRuntimeResponseMapper.toEntryDto(
            assistantEntry, null, HarnessResponseCatalog.Lookup.empty());

    assertTrue(userProjection.getPayload().toString().contains("request"));
    assertTrue(assistantProjection.getPayload().has("message"));
  }

  @Test
  void publicPayloadReplacesFrozenModelIdentitiesWithCurrentNames() {
    Long owner = id(90);
    Long modelId = id(91);
    String frozen = modelId.toString();
    Entry assistant =
        new Entry(
            id(82),
            id(81),
            id(80),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null),
                    null,
                    ModelSelection.model(modelId, "default"),
                    NOW,
                    null),
                null),
            NOW);
    Entry failure =
        new Entry(
            id(83),
            id(81),
            id(82),
            new ModelAttemptFailurePayload(
                new ModelAttemptSnapshot(1, 0, "partial", ""),
                ModelSelection.model(modelId, "default"),
                NOW,
                new AssistantError("TRANSIENT", "failed"),
                NOW),
            NOW);
    HarnessResponseCatalog.Lookup lookup =
        new HarnessResponseCatalog.Lookup(
            Map.of(), Map.of(modelId, "Current Model"), Map.of(), Map.of(), driver -> Set.of());

    var assistantPayload =
        HarnessRuntimeResponseMapper.toEntryDto(assistant, null, lookup).getPayload();
    var failurePayload =
        HarnessRuntimeResponseMapper.toEntryDto(failure, null, lookup).getPayload();

    assertEquals("Current Model", assistantPayload.path("modelName").asString());
    assertEquals(
        "Current Model",
        assistantPayload.path("assistantMetadata").path("model").path("modelName").asString());
    assertEquals("Current Model", failurePayload.path("model").path("modelName").asString());
    assertFalse(assistantPayload.toString().contains(frozen));
    assertFalse(failurePayload.toString().contains(frozen));

    var missing =
        HarnessRuntimeResponseMapper.toEntryDto(
                assistant, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload();
    assertTrue(missing.path("modelName").isNull());
    assertTrue(missing.path("assistantMetadata").path("model").path("modelName").isNull());
  }

  @Test
  void systemKeepsItsCursorAndOnlySectionMetadata() {
    // Keep the WS/HTTP cursor chain intact without returning the private prompt.
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    Entry system =
        new Entry(
            id(80),
            root.sessionId(),
            root.id(),
            new SystemPayload(Map.of("agent", "private instructions"), List.of(), List.of(), true),
            NOW);
    var dto =
        HarnessRuntimeResponseMapper.toEntryDto(
            system, null, HarnessResponseCatalog.Lookup.empty());
    assertEquals(EntryType.SYSTEM, dto.getEntryType());
    assertEquals(root.id().toString(), dto.getParentEntryId());
    assertEquals(idText(80), dto.getEntryId());
    assertEquals("agent", dto.getPayload().path("sections").get(0).path("name").asText());
    assertFalse(dto.getPayload().toString().contains("private instructions"));
  }

  @Test
  void turnStartExposesOnlyControlIdWithoutTheFrozenIdentity() {
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    BranchSettings settings = ((RootPayload) root.payload()).settings();
    var identity =
        new TurnIdentity(
            id(73),
            id(70),
            Long.valueOf(999L),
            new TurnIdentity.AgentRef(settings.agentId(), id(70), "builtin"),
            null,
            List.of(),
            1L);
    Entry start =
        new Entry(
            id(75),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(76), identity),
            NOW);

    var payload =
        HarnessRuntimeResponseMapper.toEntryDto(start, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload();

    assertEquals(idText(73), payload.path("controlId").asString());
    assertFalse(payload.has("turnId"));
    assertFalse(payload.has("modelNames"));
    assertFalse(payload.has("identity"));
  }

  @Test
  void snapshotAndTurnStartExposeCurrentNamesWithoutEffectiveModelInEntrySettings() {
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    BranchSettings settings = ((RootPayload) root.payload()).settings();
    Entry start =
        new Entry(
            id(75),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(76), null),
            NOW);
    HarnessResponseCatalog.Lookup lookup =
        new HarnessResponseCatalog.Lookup(
            Map.of(settings.agentId(), "assistant"),
            Map.of(),
            Map.of(),
            Map.of(
                settings,
                new HarnessResponseCatalog.BranchView(
                    "builtin", "Current Model", "default", "Current Model", 128000)),
            driver -> Set.of("modelId", "variant"));
    ThreadSnapshot snapshot =
        snapshot(
            HarnessRuntimeTestFixtures.thread(id(1), start.id()),
            new EntryPath(List.of(root, start)),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.IDLE,
            null,
            List.of());

    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(snapshot, Map.of(), lookup);

    assertEquals("assistant", dto.getThread().getBranchSettings().getAgentName());
    assertEquals("Current Model", dto.getThread().getBranchSettings().getModelName());
    assertEquals("default", dto.getThread().getBranchSettings().getVariant());
    assertEquals(
        "Current Model", dto.getThread().getBranchSettings().getExecution().getModelName());
    assertEquals(128000, dto.getThread().getContextWindow());
    for (HarnessSessionEntryDTO entry : dto.getEntries()) {
      var entrySettings = entry.getPayload().path("settings");
      assertEquals(settings.agentId().toString(), entrySettings.path("agentId").asString());
      assertEquals("assistant", entrySettings.path("agentName").asString());
      assertEquals("builtin", entrySettings.path("execution").path("driver").asString());
      assertEquals("Current Model", entrySettings.path("execution").path("modelName").asString());
      assertFalse(entrySettings.has("modelName"));
      assertFalse(entrySettings.has("variant"));
      assertFalse(entry.getPayload().has("identity"));
    }
  }

  @Test
  void compactionStartExposesItsChildThreadButNotItsPrivateRunMetadata() {
    // 压缩卡片凭子线程打开执行过程；执行选择、预算与 Join 仍属内部事实。
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    BranchSettings settings = ((RootPayload) root.payload()).settings();
    Entry start =
        new Entry(
            id(75),
            root.sessionId(),
            root.id(),
            new CompactionStartPayload(
                new CompactionStart(
                    CompactionMode.SUMMARY,
                    CompactionTrigger.USER_REQUEST,
                    root.id(),
                    id(77),
                    id(78)),
                settings,
                id(76),
                null),
            NOW);

    var compaction =
        HarnessRuntimeResponseMapper.toEntryDto(start, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload()
            .path("compaction");

    assertEquals(idText(77), compaction.path("childThreadId").asString());
    assertTrue(compaction.path("joinInvocationId").isNull());
    assertFalse(compaction.has("execution"));
  }

  @Test
  void projectsEntriesAndQueuedCommandsFromSnapshot() {
    // Entry parent、费用投影与快照内仍待处理的命令都保持 durable facts。
    HarnessSessionEntryDTO root =
        HarnessRuntimeResponseMapper.toEntryDto(
            HarnessRuntimeTestFixtures.rootEntry(), null, HarnessResponseCatalog.Lookup.empty());
    HarnessUsageCostDTO usageCost = new HarnessUsageCostDTO();
    usageCost.setCurrency("USD");
    usageCost.setAmount("0.010000000000");
    HarnessSessionEntryDTO user =
        HarnessRuntimeResponseMapper.toEntryDto(
            HarnessRuntimeTestFixtures.userMessageEntry(),
            usageCost,
            HarnessResponseCatalog.Lookup.empty());
    assertNull(root.getParentEntryId());
    assertEquals(EntryType.ROOT, root.getEntryType());
    assertNull(root.getUsageCost());
    assertEquals(idText(2), user.getParentEntryId());
    assertEquals(EntryType.MESSAGE, user.getEntryType());
    assertEquals("USD", user.getUsageCost().getCurrency());
    assertEquals("0.010000000000", user.getUsageCost().getAmount());

    var queued = HarnessRuntimeTestFixtures.queuedUserMessageCommand();
    ThreadSnapshot source = HarnessRuntimeTestFixtures.idleSnapshot();
    ThreadSnapshot withQueued =
        snapshot(
            source.thread(),
            new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry())),
            List.of(queued),
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.RUNNING,
            null,
            List.of());
    HarnessThreadCommandDTO queuedDto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
                withQueued, Map.of(), HarnessResponseCatalog.Lookup.empty())
            .getQueuedCommands()
            .getFirst();

    assertEquals(ThreadCommandState.QUEUED, queuedDto.getState());
    assertNull(queuedDto.getCancelledAt());
    assertEquals(4L, queuedDto.getSequence());
    assertEquals(NOW, queuedDto.getCreatedAt());
  }

  @Test
  void projectsActiveAssistantOutputTypedContentErrorAndResultEntry() {
    // RUNNING/SUCCEEDED/FAILED 三种合法形状共同覆盖 contents/sequence/error/resultEntry 契约。
    GenerationProjection running =
        generation(
            GenerationStatus.RUNNING,
            1,
            7L,
            List.of(new TextMessageContent("partial"), new ThinkingMessageContent("thinking")),
            null,
            null,
            List.of());
    HarnessActiveAssistantOutputDTO runningDto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
                modelSnapshot(running, List.of()), Map.of(), HarnessResponseCatalog.Lookup.empty())
            .getActiveAssistantOutput();
    assertEquals(idText(10), runningDto.getGenerationId());
    assertEquals(idText(2), runningDto.getTurnStartEntryId());
    assertEquals(idText(3), runningDto.getRequestHeadEntryId());
    assertEquals(GenerationStatus.RUNNING, runningDto.getStatus());
    assertEquals(1, runningDto.getAttempt());
    assertEquals(7L, runningDto.getSequence());
    assertEquals(
        List.of(
            HarnessAgentMessageContentDTO.Type.TEXT, HarnessAgentMessageContentDTO.Type.THINKING),
        runningDto.getContents().stream().map(HarnessAgentMessageContentDTO::getType).toList());
    assertEquals("partial", runningDto.getContents().get(0).getText());
    assertEquals("thinking", runningDto.getContents().get(1).getText());
    assertNull(runningDto.getError());
    assertNull(runningDto.getResultEntryId());
    assertEquals(NOW, runningDto.getCreatedAt());
    assertEquals(NOW.plusSeconds(1), runningDto.getUpdatedAt());

    GenerationProjection succeeded =
        generation(
            GenerationStatus.SUCCEEDED,
            2,
            8L,
            List.of(new TextMessageContent("answer")),
            null,
            id(4),
            List.of());
    HarnessActiveAssistantOutputDTO succeededDto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
                modelSnapshot(succeeded, List.of()),
                Map.of(),
                HarnessResponseCatalog.Lookup.empty())
            .getActiveAssistantOutput();
    assertEquals(GenerationStatus.SUCCEEDED, succeededDto.getStatus());
    assertEquals(8L, succeededDto.getSequence());
    assertEquals("answer", succeededDto.getContents().getFirst().getText());
    assertEquals(idText(4), succeededDto.getResultEntryId());
    assertNull(succeededDto.getError());

    AssistantError error = new AssistantError("TRANSIENT", "provider unavailable");
    GenerationProjection failed =
        generation(GenerationStatus.FAILED, 3, 9L, List.of(), error, null, List.of());
    HarnessActiveAssistantOutputDTO failedDto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
                modelSnapshot(failed, List.of()), Map.of(), HarnessResponseCatalog.Lookup.empty())
            .getActiveAssistantOutput();
    assertEquals(GenerationStatus.FAILED, failedDto.getStatus());
    assertEquals("TRANSIENT", failedDto.getError().getCode());
    assertEquals("Execution failed", failedDto.getError().getMessage());
    assertTrue(failedDto.getContents().isEmpty());
    assertNull(failedDto.getResultEntryId());
  }

  @Test
  void projectsBoundAndUnboundToolInvocationShapes() {
    // 冻结 binding 的 environment/codec 字段与 unknown-tool fallback 必须分别完整投影。
    ToolApproval approval =
        ToolApproval.request(NOW, "requires approval", null)
            .decide(
                ToolApprovalDecision.ALLOWED,
                new UUID(0, 80),
                id(81),
                "requires approval",
                NOW.plusSeconds(1));
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent("ok")), false, "{\"durationMs\":1}");
    ToolInvocation bound =
        toolInvocation(
            ToolInvocationStatus.SUCCEEDED, environmentToolBinding(), approval, result, null, 1);
    ToolInvocationDTO boundDto = HarnessRuntimeResponseMapper.toToolInvocationDto(bound);

    assertEquals("bash", boundDto.getToolName());
    assertEquals("bash", boundDto.getRendererKey());
    assertEquals("1118481", boundDto.getEnvironmentId());
    assertEquals(approval, new ToolApprovalJsonCodec().decodeNode(boundDto.getApproval()));
    assertEquals(result, ToolResultJsonCodec.decode(JsonValues.write(boundDto.getResult())));
    assertNull(boundDto.getError());

    ToolInvocationError error = new ToolInvocationError("FAILED", "unknown tool");
    ToolInvocation unbound =
        toolInvocation(ToolInvocationStatus.FAILED, null, null, null, error, 0);
    ToolInvocationDTO unboundDto = HarnessRuntimeResponseMapper.toToolInvocationDto(unbound);

    assertEquals("tool", unboundDto.getRendererKey());
    assertNull(unboundDto.getEnvironmentId());
    assertNull(unboundDto.getApproval());
    assertNull(unboundDto.getResult());
    assertEquals(
        error,
        StrictJson.standard().read(unboundDto.getError(), ToolInvocationError.class, "error"));
    assertEquals(idText(100), unboundDto.getId());
    assertEquals(idText(10), unboundDto.getThreadId());
    assertEquals(idText(11), unboundDto.getTurnStartEntryId());
    assertEquals(idText(4), unboundDto.getAssistantEntryId());
    assertEquals(0, unboundDto.getCallIndex());
    assertEquals("call-1", unboundDto.getToolCallId());
    assertEquals("{\"x\":1}", unboundDto.getArgumentsJson());
    assertEquals(NOW, unboundDto.getCreatedAt());
    assertEquals(NOW.plusSeconds(1), unboundDto.getUpdatedAt());
  }

  @Test
  void projectsModelSnapshotQueuesFailuresAndDisabledCompaction() {
    // Model phase snapshot 必须按稳定顺序返回 entries/queue/active output/failed attempts。
    FailureProjection failure =
        new FailureProjection(
            1,
            3,
            "first partial",
            "first thought",
            ProviderErrorKind.TRANSIENT.name(),
            NOW,
            NOW.plusSeconds(2));
    ThreadSnapshot snapshot =
        modelSnapshot(
            GenerationStatus.RUNNING,
            List.of(HarnessRuntimeTestFixtures.queuedUserMessageCommand()),
            List.of(failure));

    HarnessUsageCostDTO usageCost = new HarnessUsageCostDTO();
    usageCost.setCurrency("USD");
    usageCost.setAmount("0.010000000000");
    Map<Long, HarnessUsageCostDTO> usageCosts = Map.of(id(3), usageCost);
    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
            snapshot, usageCosts, HarnessResponseCatalog.Lookup.empty());

    assertEquals(3L, dto.getThread().getVersion());
    assertEquals(3, dto.getEntries().size());
    assertEquals(
        List.of(EntryType.ROOT, EntryType.TURN_START, EntryType.MESSAGE),
        dto.getEntries().stream().map(HarnessSessionEntryDTO::getEntryType).toList());
    // 读取时费用按 entry id 精确落位：只有被投影的 Entry 有值，其余显式缺席。
    assertEquals("0.010000000000", dto.getEntries().get(2).getUsageCost().getAmount());
    assertNull(dto.getEntries().get(0).getUsageCost());
    assertNull(dto.getEntries().get(1).getUsageCost());
    assertEquals(1, dto.getQueuedCommands().size());
    assertEquals(GenerationStatus.RUNNING, dto.getActiveAssistantOutput().getStatus());
    assertEquals("partial", dto.getActiveAssistantOutput().getContents().getFirst().getText());
    assertTrue(dto.getToolInvocations().isEmpty());
    assertEquals(1, dto.getGenerationFailures().size());
    assertEquals(idText(10), dto.getGenerationFailures().getFirst().getGenerationId());
    assertEquals(idText(2), dto.getGenerationFailures().getFirst().getTurnStartEntryId());
    assertEquals(idText(3), dto.getGenerationFailures().getFirst().getRequestHeadEntryId());
    assertEquals(1, dto.getGenerationFailures().getFirst().getAttempt());
    assertEquals(3L, dto.getGenerationFailures().getFirst().getSequence());
    assertEquals("first partial", dto.getGenerationFailures().getFirst().getText());
    assertEquals("first thought", dto.getGenerationFailures().getFirst().getThinking());
    assertEquals("TRANSIENT", dto.getGenerationFailures().getFirst().getErrorCode());
    assertEquals("Execution failed", dto.getGenerationFailures().getFirst().getErrorMessage());
    assertEquals(NOW, dto.getGenerationFailures().getFirst().getFailedAt());
    assertEquals(NOW.plusSeconds(2), dto.getGenerationFailures().getFirst().getRetryAt());
    assertNull(dto.getBaseEntryId());
  }

  /** 测试意图：快照投影按同批最近的同键前序调用填写静态 toolCallId，其他调用保持 null。 */
  @Test
  void projectsNearestSameFilePredecessorInToolBatch() {
    ThreadSnapshot snapshot =
        withToolSiblings(
            toolSnapshot(ToolInvocationStatus.READY),
            List.of(
                fileMutationInvocation(0, "call-1", "edit", "{\"path\":\"/a/b\"}"),
                fileMutationInvocation(1, "call-2", "edit", "{\"path\":\"/other\"}"),
                fileMutationInvocation(2, "call-3", "edit", "{\"path\":\"/a/x/../b\"}"),
                fileMutationInvocation(3, "call-4", "write", "{\"path\":\"/a/b\"}"),
                fileMutationInvocation(4, "call-5", "edit", "{\"path\":\"/a/b\"}")));
    when(snapshot.toolSiblings().get(4).assistantEntryId()).thenReturn(id(9));

    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
            snapshot, Map.of(), HarnessResponseCatalog.Lookup.empty());

    assertNull(dto.getToolInvocations().get(0).getQueuedBehindToolCallId());
    assertNull(dto.getToolInvocations().get(1).getQueuedBehindToolCallId());
    assertEquals("call-1", dto.getToolInvocations().get(2).getQueuedBehindToolCallId());
    assertEquals("call-3", dto.getToolInvocations().get(3).getQueuedBehindToolCallId());
    assertNull(dto.getToolInvocations().get(4).getQueuedBehindToolCallId());
  }

  @Test
  void projectsToolSnapshotAndEnabledCompaction() {
    // Tool phase snapshot 必须同时暴露已成功 Model 与完整 sibling，并清空 disabledReason。
    ThreadSnapshot snapshot = toolSnapshot(ToolInvocationStatus.WAITING_APPROVAL);

    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
            snapshot, Map.of(), HarnessResponseCatalog.Lookup.empty());

    assertEquals(4, dto.getEntries().size());
    assertEquals(GenerationStatus.SUCCEEDED, dto.getActiveAssistantOutput().getStatus());
    assertEquals(1, dto.getToolInvocations().size());
    assertEquals(
        ToolInvocationStatus.WAITING_APPROVAL, dto.getToolInvocations().getFirst().getStatus());
    assertTrue(dto.getGenerationFailures().isEmpty());
    assertNull(dto.getBaseEntryId());
    HarnessManualCompactionDTO availability =
        HarnessRuntimeResponseMapper.toManualCompactionDto(ManualCompactionAvailability.enabled());
    assertTrue(availability.getAvailable());
    assertNull(availability.getDisabledReason());
  }
}
