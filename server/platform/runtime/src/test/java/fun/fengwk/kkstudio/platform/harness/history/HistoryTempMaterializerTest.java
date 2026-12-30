package fun.fengwk.kkstudio.platform.harness.history;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class HistoryTempMaterializerTest {

  /** 导出的历史包含任务结果，文本与 Builtin 模型输入一致。 */
  @Test
  @SuppressWarnings("unchecked")
  void rendersJobResultNotificationAsModelInputText() {
    var publisher = mock(ExecutionTempPublisher.class);
    @SuppressWarnings("unchecked")
    ObjectProvider<ExecutionTempPublisher> publishers = mock(ObjectProvider.class);
    when(publishers.getObject()).thenReturn(publisher);
    var materializer = new HistoryTempMaterializer(mock(ObjectProvider.class), publishers);
    var notification =
        new NotificationPayload(
            UUID.randomUUID(),
            NotificationKind.JOB_RESULT,
            nextTestId(),
            new JobReceipt(
                "job-1",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "build",
                null,
                null,
                "artifact ready",
                null,
                null,
                JobSource.NATIVE),
            null);
    var id = nextTestId();
    var execution = new TempExecutionTarget(id, id, id, id, id, "/work");
    var entry = new Entry(nextTestId(), nextTestId(), nextTestId(), notification, Instant.EPOCH);

    materializer.publish(
        execution,
        "history.md",
        List.of(new HistoryTempMaterializer.Section("Conversation", List.of(entry))));

    var bytes = ArgumentCaptor.forClass(byte[].class);
    verify(publisher).publish(eq(execution), eq("history.md"), bytes.capture());
    assertEquals(
        "# Session history\n\n## Conversation\n\n### USER\n\n"
            + NotificationText.modelInput(notification)
            + "\n\n",
        new String(bytes.getValue(), StandardCharsets.UTF_8));
  }
}
