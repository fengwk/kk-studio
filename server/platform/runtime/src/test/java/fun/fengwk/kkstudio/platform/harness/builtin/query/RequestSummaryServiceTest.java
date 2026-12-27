package fun.fengwk.kkstudio.platform.harness.builtin.query;

import static fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;
import java.util.UUID;

class RequestSummaryServiceTest {

  @Test
  void returnsNoThreadSummaryWithoutFrozenOwnership() {
    // A visible Thread without an open, attributed turn cannot disclose a request.
    var runtime = mock(HarnessRuntime.class);
    var thread = HarnessRuntimeTestFixtures.thread(HarnessRuntimeTestFixtures.rootEntry().id());
    when(runtime.getThreadHistory(thread.id()))
        .thenReturn(
            new ThreadHistory(
                thread, new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry()))));
    var service = new RequestSummaryService(runtime, mock(ModelRepository.class));

    assertNull(service.getThreadRequestSummary(new UUID(0, 8), thread.id()).getMessages());
  }

  @Test
  void returnsTypedMessagesForOwnedOpenTurn() {
    var runtime = mock(HarnessRuntime.class);
    var service = new RequestSummaryService(runtime, mock(ModelRepository.class));
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    var settings = HarnessRuntimeTestFixtures.settings();
    var owner = id(144);
    var identity =
        new TurnIdentity(
            id(146),
            id(145),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), owner, "builtin"),
            null,
            List.of(),
            root.id(),
            0);
    var start =
        new Entry(
            id(148),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, identity),
            root.createdAt());
    var userFixture = HarnessRuntimeTestFixtures.userMessageEntry();
    var user =
        new Entry(
            userFixture.id(),
            root.sessionId(),
            start.id(),
            userFixture.payload(),
            root.createdAt());
    var answerFixture = HarnessRuntimeTestFixtures.plainAssistantEntry();
    var answer =
        new Entry(
            answerFixture.id(),
            root.sessionId(),
            user.id(),
            answerFixture.payload(),
            root.createdAt());
    var thread = HarnessRuntimeTestFixtures.thread(answer.id());
    when(runtime.getThreadHistory(thread.id()))
        .thenReturn(new ThreadHistory(thread, new EntryPath(List.of(root, start, user, answer))));

    assertEquals(
        List.of(message(AgentMessageRole.USER, 1), message(AgentMessageRole.ASSISTANT, 1)),
        service.getThreadRequestSummary(owner, thread.id()).getMessages());
    assertNull(service.getThreadRequestSummary(id(99), thread.id()).getMessages());
  }

  @Test
  void compactionOutputCanPreviewItsHistoricalRequest() {
    var runtime = mock(HarnessRuntime.class);
    var modelRepository = mock(ModelRepository.class);
    var service = new RequestSummaryService(runtime, modelRepository);
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    Entry userFixture = HarnessRuntimeTestFixtures.userMessageEntry();
    Entry assistantFixture = HarnessRuntimeTestFixtures.plainAssistantEntry();
    var settings = HarnessRuntimeTestFixtures.settings();
    var owner = id(144);
    var identity =
        new TurnIdentity(
            id(146),
            id(145),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), owner, "builtin"),
            null,
            List.of(),
            root.id(),
            0);
    var start =
        new Entry(
            id(148),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, identity),
            root.createdAt());
    var input =
        new Entry(
            userFixture.id(),
            root.sessionId(),
            start.id(),
            userFixture.payload(),
            userFixture.createdAt());
    var answer =
        new Entry(
            assistantFixture.id(),
            root.sessionId(),
            input.id(),
            assistantFixture.payload(),
            assistantFixture.createdAt());
    var normalEnd =
        new Entry(
            id(150),
            root.sessionId(),
            answer.id(),
            new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, false, null, null),
            root.createdAt());
    var retainedStart =
        new Entry(
            id(152),
            root.sessionId(),
            normalEnd.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1)),
            root.createdAt());
    var retainedInput =
        new Entry(
            id(153),
            root.sessionId(),
            retainedStart.id(),
            new MessagePayload(AgentMessage.user("retained input"), null, null),
            root.createdAt());
    var retainedAnswer =
        new Entry(
            id(154),
            root.sessionId(),
            retainedInput.id(),
            assistantFixture.payload(),
            root.createdAt());
    var retainedEnd =
        new Entry(
            id(155),
            root.sessionId(),
            retainedAnswer.id(),
            new TurnEndPayload(retainedStart.id(), TurnEndOutcome.COMPLETED, false, null, null),
            root.createdAt());
    var compactionOwner = id(156);
    var compactionIdentity =
        new TurnIdentity(
            id(157),
            id(145),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), compactionOwner, "builtin"),
            null,
            List.of(),
            retainedEnd.id(),
            0);
    var compactionStart =
        new Entry(
            id(151),
            root.sessionId(),
            retainedEnd.id(),
            new TurnStartPayload(
                TurnStartReason.COMPACTION,
                settings,
                id(1),
                CompactionStart.pending(CompactionTrigger.THRESHOLD, normalEnd.id()),
                compactionIdentity),
            root.createdAt());
    var modelId = id(901);
    when(modelRepository.getById(compactionOwner, modelId))
        .thenReturn(
            Model.builder()
                .id(modelId)
                .ownerUserId(compactionOwner)
                .name("summary-model")
                .kind(ModelKind.MODEL)
                .build());
    var compressed =
        new Entry(
            id(149),
            root.sessionId(),
            compactionStart.id(),
            new CompactionPayload(
                "compressed summary",
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(1, 2, 3, 4, Map.of(), null, null),
                    null,
                    new ModelSelection(
                        new FrozenModelIdentity(compactionOwner, modelId).encode(), null),
                    null,
                    null)),
            root.createdAt());
    when(runtime.getSessionEntryPath(root.sessionId(), compressed.id()))
        .thenReturn(
            new EntryPath(
                List.of(
                    root,
                    start,
                    input,
                    answer,
                    normalEnd,
                    retainedStart,
                    retainedInput,
                    retainedAnswer,
                    retainedEnd,
                    compactionStart,
                    compressed)));

    var denied =
        assertThrows(
            DomainException.class,
            () -> service.previewHistorical(owner, root.sessionId(), compressed.id()));
    assertEquals("REQUEST_PREVIEW_PRIVATE", denied.reason());
    verifyNoInteractions(modelRepository);
    var preview = service.previewHistorical(compactionOwner, root.sessionId(), compressed.id());

    assertEquals("summary-model", preview.getModelName());
    assertEquals(compactionStart.id().toString(), preview.getSourceHeadEntryId());
    assertEquals(root.createdAt(), preview.getRecordedAt());
    assertEquals(
        List.of(message(AgentMessageRole.USER, 1), message(AgentMessageRole.ASSISTANT, 1)),
        preview.getMessages());
  }

  @Test
  void onlyHistoricalConfigurationOwnerGetsAStructuralSummary() {
    // The authenticated actor executed a shared Agent, but only its frozen owner can inspect it.
    var runtime = mock(HarnessRuntime.class);
    var service = new RequestSummaryService(runtime, mock(ModelRepository.class));
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    Entry user = HarnessRuntimeTestFixtures.userMessageEntry();
    Entry assistant = HarnessRuntimeTestFixtures.plainAssistantEntry();
    var settings = HarnessRuntimeTestFixtures.settings();
    var owner = id(44);
    var actor = id(45);
    var identity =
        new TurnIdentity(
            id(46),
            actor,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), owner, "builtin"),
            null,
            List.of(),
            root.id(),
            0);
    var system =
        new Entry(
            id(48),
            root.sessionId(),
            root.id(),
            new SystemPayload(Map.of("agent", "private prompt"), List.of(), List.of(), true),
            root.createdAt());
    var start =
        new Entry(
            user.parentEntryId(),
            root.sessionId(),
            system.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, identity),
            root.createdAt());
    var output =
        new Entry(
            assistant.id(),
            root.sessionId(),
            user.id(),
            assistant.payload(),
            assistant.createdAt());
    when(runtime.getSessionEntryPath(root.sessionId(), output.id()))
        .thenReturn(new EntryPath(List.of(root, system, start, user, output)));

    var failure =
        assertThrows(
            DomainException.class,
            () -> service.previewHistorical(actor, root.sessionId(), output.id()));
    assertEquals("REQUEST_PREVIEW_PRIVATE", failure.reason());
    var summary = service.previewHistorical(owner, root.sessionId(), output.id());
    assertEquals(user.id().toString(), summary.getSourceHeadEntryId());
    assertEquals(List.of(message(AgentMessageRole.USER, 1)), summary.getMessages());
  }

  @Test
  void assistantPreviewShowsCurrentModelNameAndEmptyAfterDeletion() {
    var runtime = mock(HarnessRuntime.class);
    var modelRepository = mock(ModelRepository.class);
    var service = new RequestSummaryService(runtime, modelRepository);
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    var settings = HarnessRuntimeTestFixtures.settings();
    var owner = id(61);
    var modelId = id(62);
    var identity =
        new TurnIdentity(
            id(63),
            id(64),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), owner, "builtin"),
            null,
            List.of(),
            root.id(),
            0);
    var start =
        new Entry(
            id(65),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, identity),
            root.createdAt());
    var user =
        new Entry(
            id(66),
            root.sessionId(),
            start.id(),
            HarnessRuntimeTestFixtures.userMessageEntry().payload(),
            root.createdAt());
    var answer =
        new Entry(
            id(67),
            root.sessionId(),
            user.id(),
            new MessagePayload(
                new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("ok"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(1, 2, 3, 4, Map.of(), null, null),
                    null,
                    ModelSelection.model(
                        new FrozenModelIdentity(owner, modelId).encode(), "default"),
                    null,
                    null),
                null),
            root.createdAt());
    when(runtime.getSessionEntryPath(root.sessionId(), answer.id()))
        .thenReturn(new EntryPath(List.of(root, start, user, answer)));
    when(modelRepository.getById(owner, modelId))
        .thenReturn(
            Model.builder()
                .id(modelId)
                .ownerUserId(owner)
                .name("Current Model")
                .kind(ModelKind.MODEL)
                .build());

    assertEquals(
        "Current Model",
        service.previewHistorical(owner, root.sessionId(), answer.id()).getModelName());

    when(modelRepository.getById(owner, modelId)).thenReturn(null);
    assertEquals(
        null, service.previewHistorical(owner, root.sessionId(), answer.id()).getModelName());
  }

  private static HarnessRequestSummaryMessageDTO message(AgentMessageRole role, int contentCount) {
    HarnessRequestSummaryMessageDTO dto = new HarnessRequestSummaryMessageDTO();
    dto.setRole(role);
    dto.setContentCount(contentCount);
    return dto;
  }
}
