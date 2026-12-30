package fun.fengwk.kkstudio.harness.tool.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 参数与输出契约参考 pi-base job_list/job_cancel，执行范围为 KK 当前线程。 */
class JobToolTest {
  private final Long thread = TestIds.id(25001L);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final Instant now = Instant.parse("2026-01-01T00:00:30Z");

  private String execute(boolean cancel, String input) {
    var tool = new JobTool(cancel, () -> runtime);
    var context =
        new ToolExecutionContext(
            TestIds.id(25002L),
            thread,
            thread,
            now,
            TurnMediaCapabilities.NONE,
            Optional.empty(),
            null);
    var result =
        tool.execute(
                new ToolExecutionRequest(
                    tool.descriptor(),
                    new ToolCall("call", tool.descriptor().name(), input),
                    Duration.ZERO,
                    context),
                ignored -> {})
            .result();
    return ((TextResultContent) result.contents().getFirst()).text();
  }

  @Test
  void emptyAndPopulatedList() {
    when(runtime.listOwnJobs(thread)).thenReturn(List.of());
    assertEquals("No background tasks are running.", execute(false, "{}"));
    when(runtime.listOwnJobs(thread))
        .thenReturn(
            List.of(
                new JobView(
                    "job",
                    JobKind.SUBAGENT,
                    JobStatus.RUNNING,
                    "Review",
                    null,
                    null,
                    "read: file",
                    2,
                    1,
                    1,
                    thread,
                    now.minusSeconds(30),
                    now.plusSeconds(60),
                    null,
                    true,
                    JobSource.NATIVE)));
    assertEquals(
        "job | SUBAGENT | Review | RUNNING | elapsed=30s | read: file | waiting=2 | deadline=2026-01-01T00:01:30Z",
        execute(false, "{}"));
  }

  @Test
  void mixedCancellationAndDuplicateIds() {
    when(runtime.cancelOwnJob(thread, "a")).thenReturn("Cancellation requested.");
    when(runtime.cancelOwnJob(thread, "b")).thenReturn("Already finished.");
    when(runtime.cancelOwnJob(thread, "c")).thenReturn("Not found.");
    when(runtime.cancelOwnJob(thread, "bad")).thenThrow(new IllegalArgumentException());
    String result = execute(true, "{\"ids\":[\"a\",\"b\",\"c\",\"bad\",\"a\"]}");
    assertEquals(
        "a: Cancellation requested. The task is recorded as cancelled once it has stopped; no separate result will resume your work.\nb: Already finished.\nc: Not found.\nbad: Invalid Job ID.\na: Cancellation requested. The task is recorded as cancelled once it has stopped; no separate result will resume your work.",
        result);
    verify(runtime, times(2)).cancelOwnJob(thread, "a");
  }

  @Test
  void rejectsEmptyAndMalformedArguments() {
    assertThrows(IllegalArgumentException.class, () -> execute(true, "{\"ids\":[]}"));
    assertThrows(IllegalArgumentException.class, () -> execute(true, "{\"ids\":[1]}"));
    assertThrows(IllegalArgumentException.class, () -> execute(false, "{\"ids\":[]}"));
    verifyNoInteractions(runtime);
  }
}
