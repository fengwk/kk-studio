package fun.fengwk.kkstudio.platform.harness.model;

import static fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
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
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ProviderRequestPreviewService;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;

class ProviderRequestPreviewServiceTest {
  @Test
  void compactionOutputCanPreviewItsHistoricalRequest() {
    var runtime = mock(HarnessRuntime.class);
    var service = new ProviderRequestPreviewService(runtime);
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    Entry userFixture = HarnessRuntimeTestFixtures.userMessageEntry();
    Entry assistantFixture = HarnessRuntimeTestFixtures.plainAssistantEntry();
    var settings = HarnessRuntimeTestFixtures.settings();
    var owner = id(144);
    var identity =
        new TurnIdentity(
            id(146),
            id(145),
            new TurnIdentity.AgentSnapshot(id(147), owner, "v1", "builtin", settings, "{}"),
            null,
            "shared",
            root.id(),
            0);
    var start =
        new Entry(
            id(148),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(
                TurnStartReason.INPUT, settings, id(1), null, null, null, null, null, identity),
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
            new TurnIdentity.AgentSnapshot(
                id(158), compactionOwner, "v2", "builtin", settings, "{}"),
            null,
            "shared",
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
                100_000,
                16_384,
                CompactionStart.pending(CompactionTrigger.MANUAL, normalEnd.id()),
                null,
                null,
                compactionIdentity),
            root.createdAt());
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
                    ModelSelection.group("summary-model"),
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
    var preview = service.previewHistorical(compactionOwner, root.sessionId(), compressed.id());

    assertEquals("summary-model", preview.getModelName());
    assertEquals(compactionStart.id().toString(), preview.getSourceHeadEntryId());
    assertEquals(
        "{\"messages\":[{\"role\":\"USER\",\"contentCount\":1},{\"role\":\"ASSISTANT\",\"contentCount\":1}]}",
        preview.getBodyJson());
  }

  @Test
  void onlyHistoricalConfigurationOwnerGetsAStructuralSummary() {
    // The authenticated actor executed a shared Agent, but only its frozen owner can inspect it.
    var runtime = mock(HarnessRuntime.class);
    var service = new ProviderRequestPreviewService(runtime);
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
            new TurnIdentity.AgentSnapshot(id(47), owner, "v1", "builtin", settings, "{}"),
            null,
            "shared",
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
            new TurnStartPayload(
                TurnStartReason.INPUT, settings, id(1), null, null, null, null, null, identity),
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
    assertEquals("{\"messages\":[{\"role\":\"USER\",\"contentCount\":1}]}", summary.getBodyJson());
  }
}
