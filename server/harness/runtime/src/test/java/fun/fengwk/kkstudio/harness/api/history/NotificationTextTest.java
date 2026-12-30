package fun.fengwk.kkstudio.harness.api.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.xml.sax.InputSource;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import javax.xml.parsers.DocumentBuilderFactory;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 子任务与 shell 共用的结构化完成消息渲染契约。 */
class NotificationTextTest {

  private static final Long CHILD_THREAD_ID = TestIds.id(170L);

  private static JobReceipt receipt(JobStatus status, String report, String error) {
    return new JobReceipt(
        "job-1",
        JobKind.SUBAGENT,
        status,
        "Inspect workspace",
        "call-1",
        CHILD_THREAD_ID,
        report,
        error,
        null,
        JobSource.NATIVE);
  }

  @Test
  void rendersCompletedSubagentMessageWithStructuredFields() {
    String message = NotificationText.render(receipt(JobStatus.COMPLETED, "all tests pass", null));

    assertEquals(
        """
        <job_result id="job-1" kind="SUBAGENT" status="COMPLETED">
        <title>Inspect workspace</title>
        <thread_id>%s</thread_id>
        <result>
        all tests pass
        </result>
        </job_result>"""
            .formatted(CHILD_THREAD_ID),
        message);
  }

  @Test
  void rendersUnfinishedJobsWithResumeHint() {
    for (var status : List.of(JobStatus.FAILED, JobStatus.CANCELLED)) {
      String partial = status == JobStatus.FAILED ? "half a report" : null;
      String error = status == JobStatus.FAILED ? "provider failed" : "Cancelled by user";
      assertEquals(
          """
          <job_result id="job-1" kind="SUBAGENT" status="%s">
          <title>Inspect workspace</title>
          <thread_id>%s</thread_id>
          %s<error>
          %s
          </error>
          <resume>
          The subagent did not produce a final report. Its session is preserved. If continuing the work is needed and `task` is available, resume with task(thread_id=&quot;%s&quot;, prompt=&quot;...&quot;).
          </resume>
          </job_result>"""
              .formatted(
                  status,
                  CHILD_THREAD_ID,
                  partial == null ? "" : "<partial_result>\nhalf a report\n</partial_result>\n",
                  error,
                  CHILD_THREAD_ID),
          NotificationText.render(receipt(status, partial, error)));
    }
  }

  @Test
  void rendersShellResultsWithoutSubagentFields() {
    assertEquals(
        """
        <job_result id="shell-1" kind="SHELL" status="COMPLETED">
        <title>build</title>
        <result>
        output
        </result>
        </job_result>""",
        NotificationText.render(
            new JobReceipt(
                "shell-1",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "build",
                "call-1",
                null,
                "output",
                null,
                null,
                JobSource.NATIVE)));
    assertEquals(
        """
        <job_result id="shell-2" kind="SHELL" status="FAILED">
        <title>build</title>
        <partial_result>
        partial output
        </partial_result>
        <error>
        exited with code 1
        </error>
        </job_result>""",
        NotificationText.render(
            new JobReceipt(
                "shell-2",
                JobKind.SHELL,
                JobStatus.FAILED,
                "build",
                "call-2",
                null,
                "partial output",
                "exited with code 1",
                null,
                JobSource.NATIVE)));
  }

  @Test
  void rendersJobWaitReminderFromStructuredFields() {
    for (int i = 1; i <= 2; i++) {
      var reminder =
          new NotificationPayload(
              TestIds.key(i),
              NotificationKind.JOB_WAIT_REMINDER,
              CHILD_THREAD_ID,
              null,
              new JobWaitReminder(
                  3, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell <test>"))));
      assertEquals(
          "Your current wait for these jobs began 3 minutes ago.\nIf that's expected, you can keep waiting without taking any action.\n<jobs>\n<job id=\"job\" kind=\"SHELL\" elapsed=\"5m\">Shell &lt;test&gt;</job>\n</jobs>",
          NotificationText.render(reminder));
    }
  }

  @Test
  void keepsLargeReportCompleteAndGeneratedTextStable() {
    String report = "界".repeat(10000);
    JobReceipt value = receipt(JobStatus.COMPLETED, report, null);
    String first = NotificationText.render(value);
    String second = NotificationText.render(value);
    assertEquals(first, second);
    assertTrue(first.contains(report), "model text must keep the complete report");
    assertTrue(first.getBytes(StandardCharsets.UTF_8).length > 16384);
    assertFalse(first.contains("[truncated]"));
  }

  @Test
  void roundTripsEscapedAttributesLongReportsAndTruncatedErrorsThroughXml() throws Exception {
    var parser = DocumentBuilderFactory.newInstance().newDocumentBuilder();
    String special = "\t<job> & \"quoted\" 'apostrophe'\r\n😀";
    String report = special.repeat(2000) + "</partial_result>_TAIL";
    for (var status : List.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED)) {
      String error = status == JobStatus.COMPLETED ? null : "  " + special.repeat(80);
      var job =
          new JobReceipt(
              special,
              JobKind.SUBAGENT,
              status,
              special,
              null,
              CHILD_THREAD_ID,
              report,
              error,
              null,
              JobSource.NATIVE);
      String xml = NotificationText.render(job);
      var root = parser.parse(new InputSource(new StringReader(xml))).getDocumentElement();
      assertEquals(special, root.getAttribute("id"));
      assertEquals(special, root.getElementsByTagName("title").item(0).getTextContent());
      var results =
          root.getElementsByTagName(status == JobStatus.COMPLETED ? "result" : "partial_result");
      assertEquals(1, results.getLength());
      assertEquals("\n" + report + "\n", results.item(0).getTextContent());
      if (error != null) {
        String expected = error.substring(0, error.offsetByCodePoints(0, 988)) + " [TRUNCATED]";
        assertEquals(
            "\n" + expected + "\n", root.getElementsByTagName("error").item(0).getTextContent());
      }
    }
  }

  @Test
  void boundsErrorsAtExactlyOneThousandCodePointsWithoutSplittingSurrogates() {
    for (String glyph : List.of("错", "🚀")) {
      assertEquals(glyph.repeat(1000), NotificationText.boundedError(glyph.repeat(1000)));
      String expected = glyph.repeat(988) + " [TRUNCATED]";
      assertEquals(expected, NotificationText.boundedError(glyph.repeat(1001)));
      assertEquals(expected, NotificationText.boundedError(glyph.repeat(200000)));
    }
  }

  @Test
  void distinguishesEmptyChildReportsAndMissingFailureDetails() {
    for (var report : new String[] {null, "   "}) {
      String completed = NotificationText.render(receipt(JobStatus.COMPLETED, report, null));
      assertTrue(completed.contains("<result>\n(no textual report produced)\n</result>"));
      String failed = NotificationText.render(receipt(JobStatus.FAILED, report, report));
      assertTrue(failed.contains("<error>\n(no failure detail produced)\n</error>"));
      assertFalse(failed.contains("<partial_result>"));
    }
  }
}
