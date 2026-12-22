package fun.fengwk.kkstudio.harness.api.join;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

class JobCompletionRendererTest {
  @Test
  void shellPromptNamesActualCompletionEnvelopeTag() {
    // 测试意图：shell.md 告知模型的完成消息标签必须与 Job 完成消息渲染的外层标签一致。
    String prompt = PromptRenderer.read("fun/fengwk/kkstudio/harness/prompts/tools/shell.md");
    String message =
        ThreadJoinCompletionRenderer.render(
            new JobReceipt(
                "job-1", JobKind.SHELL, JobStatus.COMPLETED, "echo", null, null, null, "ok", null));
    String tag = outerTag(message);
    assertEquals("job_result", tag, message);
    assertTrue(prompt.contains("<" + tag + ">"), prompt);
  }

  private static String outerTag(String message) {
    Matcher matcher = Pattern.compile("^<([A-Za-z][A-Za-z0-9_-]*)[\\s>]").matcher(message);
    assertTrue(matcher.find(), message);
    return matcher.group(1);
  }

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
