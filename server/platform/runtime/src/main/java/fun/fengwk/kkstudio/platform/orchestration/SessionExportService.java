package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.history.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.harness.history.HistoryTempMaterializer.Section;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;

import java.io.ByteArrayInputStream;
import java.util.function.BooleanSupplier;

/** Captures a single read snapshot, then renders and publishes outside that transaction. */
@Service
final class SessionExportService {
  private final ExecutionSessionHistory histories;
  private final ExecutionTempPublisher temp;

  SessionExportService(ExecutionSessionHistory histories, ExecutionTempPublisher temp) {
    this.histories = histories;
    this.temp = temp;
  }

  @Nullable String export(Execution execution, Long sessionId, BooleanSupplier authorized) {
    if (!authorized.getAsBoolean()) {
      return null;
    }
    var threads = histories.fixedSessionHistories(execution, sessionId);
    if (threads == null) {
      return null;
    }
    var sections =
        threads.stream()
            .map(
                thread ->
                    new Section(
                        thread.thread().name() + " (`" + thread.thread().id() + "`)",
                        thread.entries()))
            .toList();
    byte[] content = HistoryTempMaterializer.render(sections);
    String sha256 = Sha256.hex(content);
    BooleanSupplier valid =
        () -> authorized.getAsBoolean() && histories.visibleSession(execution, sessionId);
    if (!valid.getAsBoolean()) {
      return null;
    }
    return temp.publish(
            execution.tempTarget(),
            "session-" + sessionId + "-history.md",
            new CheckedTempInputStream(new ByteArrayInputStream(content), valid),
            content.length,
            sha256,
            "application/octet-stream")
        .path();
  }
}
