package fun.fengwk.kkstudio.harness.api.join;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

class JobCompletionRendererTest {
  @Test
  void promptsNameTheSharedCompletionEnvelopeTag() {
    // 测试意图：提示词中提到的完成消息与提醒标签必须与实际渲染的外层标签一致，否则模型认不出回执。
    String shellPrompt = PromptRenderer.read("fun/fengwk/kkstudio/harness/prompts/tools/shell.md");
    String taskPrompt = PromptRenderer.read("fun/fengwk/kkstudio/harness/prompts/tools/task.md");
    String rules = PromptRenderer.read("fun/fengwk/kkstudio/harness/prompts/system/7-rules.md");
    String message =
        NotificationText.render(
            new JobReceipt(
                "job-1",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "echo",
                null,
                null,
                "ok",
                null,
                null,
                JobSource.NATIVE));
    String tag = outerTag(message);
    assertEquals("job_result", tag, message);
    assertTrue(shellPrompt.contains("<" + tag + ">"), shellPrompt);
    assertTrue(taskPrompt.contains("<" + tag + ">"), taskPrompt);
    assertTrue(rules.contains("<" + tag + ">"), rules);
    assertTrue(rules.contains("<" + outerTag(SystemReminder.wrap(message)) + ">"), rules);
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
            "output & report",
            "error </error>",
            null,
            JobSource.NATIVE);
    String message = NotificationText.render(receipt);
    assertTrue(message.contains("kind=\"SHELL\" status=\"FAILED\""));
    assertTrue(message.contains("Build &lt;app&gt;"));
    assertTrue(message.contains("output &amp; report"));
    assertTrue(message.contains("error &lt;/error&gt;"));
  }

  @Test
  void omitsMissingFieldsAndIncludesEscapedJobId() {
    String message =
        NotificationText.render(
            new JobReceipt(
                "a<&",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "Build",
                null,
                null,
                null,
                null,
                null,
                JobSource.NATIVE));
    assertTrue(message.contains("id=\"a&lt;&amp;\""));
    assertFalse(message.contains("<result>"));
    assertFalse(message.contains("<partial_result>"));
    assertFalse(message.contains("<error>"));
    assertFalse(message.contains("<thread_id>"));
    assertFalse(message.contains("<resume>"));
  }
}
