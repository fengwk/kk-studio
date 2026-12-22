package fun.fengwk.kkstudio.harness.api.join;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;

class JobCompletionRendererTest {
  @Test
  void escapesReceiptFieldsWithoutChangingCloudRendering() {
    var receipt =
        new JobReceipt(
            "job",
            JobKind.SHELL,
            JobStatus.FAILED,
            "Build <app>",
            null,
            null,
            null,
            "output & report",
            "error </error>");
    String message = ThreadJoinCompletionRenderer.render(receipt);
    assertTrue(message.contains("kind=\"SHELL\" status=\"FAILED\""));
    assertTrue(message.contains("Build &lt;app&gt;"));
    assertTrue(message.contains("output &amp; report"));
    assertTrue(message.contains("error &lt;/error&gt;"));
  }

  @Test
  void omitsMissingFieldsAndIncludesEscapedJobId() {
    String message =
        ThreadJoinCompletionRenderer.render(
            new JobReceipt(
                "a<&", JobKind.SHELL, JobStatus.COMPLETED, "Build", null, null, null, null, null));
    assertTrue(message.contains("id=\"a&lt;&amp;\""));
    assertFalse(message.contains("<report>"));
    assertFalse(message.contains("<error>"));
  }
}
