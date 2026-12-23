package fun.fengwk.kkstudio.platform.harness.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.SessionEntryPage;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.thread.SystemSectionService;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;

class HarnessSessionHistoryControllerTest {
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final HarnessSessionHistoryController history =
      new HarnessSessionHistoryController(runtime, visibility, mock(SystemSectionService.class));
  private final StudioPrincipal actor =
      new StudioPrincipal(HarnessRuntimeTestFixtures.id(50), "alice", StudioRole.USER);

  @Test
  void historyPageDoesNotExposePrivateSystemAtAnIncrementalCursor() {
    // A private entry can still be the page's continuation coordinate.
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    var privateSystem =
        new SystemPayload(Map.of("agent", "private prompt"), List.of(), List.of(), true);
    var entry =
        new Entry(
            HarnessRuntimeTestFixtures.id(51),
            root.sessionId(),
            root.id(),
            privateSystem,
            root.createdAt());
    when(runtime.listSessionEntryPage(root.sessionId(), root.id(), 1))
        .thenReturn(new SessionEntryPage(List.of(entry), true));
    var page = history.listEntries(root.sessionId(), root.id(), 1, actor);
    assertEquals(entry.id().toString(), page.getNextCursor());
    assertEquals(
        "agent",
        page.getItems().getFirst().getPayload().path("sections").get(0).path("name").asText());
    assertEquals(
        14, page.getItems().getFirst().getPayload().path("sections").get(0).path("bytes").asInt());
    assertTrue(!page.getItems().getFirst().getPayload().toString().contains("private prompt"));
  }

  @Test
  void rejectsUnauthorizedSessionBeforeReadingAnyEntries() {
    var session = HarnessRuntimeTestFixtures.rootEntry().sessionId();
    doThrow(HarnessVisibility.notFound()).when(visibility).requireSession(actor, session);
    assertThrows(DomainException.class, () -> history.listEntries(session, null, 1, actor));
    verifyNoInteractions(runtime);
  }
}
