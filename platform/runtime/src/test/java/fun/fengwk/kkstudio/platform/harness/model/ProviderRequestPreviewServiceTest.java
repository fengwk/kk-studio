package fun.fengwk.kkstudio.platform.harness.model;

import static fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ProviderRequestPreviewService;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;

class ProviderRequestPreviewServiceTest {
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
            root.id());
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
