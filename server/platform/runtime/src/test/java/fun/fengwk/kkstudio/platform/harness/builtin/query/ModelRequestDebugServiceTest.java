package fun.fengwk.kkstudio.platform.harness.builtin.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

class ModelRequestDebugServiceTest {
  @Test
  void returnsNoPrivateDiagnosticsWithoutFrozenOwnership() {
    // A visible Thread without an open, attributed turn cannot disclose a request.
    var runtime = mock(HarnessRuntime.class);
    var thread = HarnessRuntimeTestFixtures.thread(HarnessRuntimeTestFixtures.rootEntry().id());
    when(runtime.getThreadHistory(thread.id()))
        .thenReturn(
            new ThreadHistory(
                thread, new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry()))));
    var service = new ModelRequestDebugService(runtime, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    var debug =
        service.getModelRequestDebug(
            new UUID(0, 8), thread.id(), new ModelSelection("model", "variant"), null);
    assertEquals(Instant.EPOCH, debug.getGeneratedAt());
    assertEquals("model", debug.getModel().getModelName());
    assertEquals("variant", debug.getModel().getVariant());
    assertNull(debug.getEnvironmentName());
    assertEquals("REQUEST_PREVIEW_UNAVAILABLE", debug.getPlanningError());
    assertNull(debug.getHistorySummary());
  }
}
