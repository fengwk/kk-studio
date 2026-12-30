package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 从任务回执或预算生成模型输入，不查询当前 Agent 名称。
 *
 * <p>子任务与 shell 共用同一条渲染路径：外层为 {@code <job_result>}，正文包含任务 ID、子对话 ID（子任务）、标题、状态、报告或部分结果、
 * 错误，以及失败或取消时继续该子对话的提示。{@code status} 不是 {@code COMPLETED} 时 {@code report} 按部分结果标注。文字中不出现 Agent
 * 名称与子任务指令原文。
 *
 * <p>错误详情在渲染为模型可见消息时按 Unicode code point 截断到 {@link #MAX_ERROR_CODE_POINTS} 以内（含截断标记）；报告与部分结果完整保留，
 * 持久化正文也不受此截断影响。
 */
public final class NotificationText {

  /** 失败/取消 error 详情在模型可见消息中允许的最大 Unicode code point 数（含截断标记）。 */
  private static final int MAX_ERROR_CODE_POINTS = 1000;

  /** 英文截断标记；计入 {@link #MAX_ERROR_CODE_POINTS}。 */
  public static final String TRUNCATION_MARKER = " [TRUNCATED]";

  private static final String ROOT = "fun/fengwk/kkstudio/harness/prompts/messages/";

  private NotificationText() {}

  /** 只有结构化通知才加一层提醒标记，模型输入和上下文估算共用。 */
  public static String modelInput(NotificationPayload notification) {
    return SystemReminder.wrap(render(notification));
  }

  public static String render(NotificationPayload notification) {
    if (notification.job() != null) {
      return render(notification.job());
    }
    JobWaitReminder reminder = notification.waitReminder();
    StringBuilder text =
        new StringBuilder()
            .append("Your current wait for these jobs began ")
            .append(reminder.elapsedMinutes())
            .append(
                " minutes ago.\nIf that's expected, you can keep waiting without taking any action.\n<jobs>\n");
    for (JobWaitReminder.Item job : reminder.jobs()) {
      text.append("<job id=\"")
          .append(escapeAttribute(job.id()))
          .append("\" kind=\"")
          .append(job.kind())
          .append("\" elapsed=\"")
          .append(job.elapsedMinutes())
          .append("m\">");
      if (job.title() != null && !job.title().isBlank()) {
        text.append(escapeText(job.title()));
      }
      text.append("</job>\n");
    }
    return text.append("</jobs>").toString();
  }

  /** 从结构化回执渲染子任务和 shell 共用的完成消息。 */
  public static String render(JobReceipt receipt) {
    Objects.requireNonNull(receipt, "receipt");
    boolean completed = receipt.status() == JobStatus.COMPLETED;
    boolean hasChildThread = receipt.childThreadId() != null;
    String report = receipt.report();
    if (completed && hasChildThread && (report == null || report.isBlank())) {
      report = "(no textual report produced)";
    }
    boolean hasReport = report != null && !report.isBlank();
    boolean hasError = receipt.error() != null || hasChildThread && !completed;
    boolean hasResume = hasChildThread && !completed;
    Map<String, Object> values = new HashMap<>();
    values.put("hasReport", hasReport);
    values.put("hasError", hasError);
    values.put("hasChildThread", hasChildThread);
    values.put("completed", completed);
    values.put("hasResume", hasResume);
    values.put("id", escapeAttribute(receipt.jobId()));
    values.put("title", escapeText(receipt.title()));
    values.put("kind", escapeAttribute(receipt.kind().name()));
    values.put("status", escapeAttribute(receipt.status().name()));
    values.put(
        "childThreadId", hasChildThread ? escapeText(receipt.childThreadId().toString()) : "");
    values.put("report", hasReport ? escapeText(report) : "");
    values.put("error", hasError ? escapeText(boundedError(receipt.error())) : "");
    values.put("resume", hasResume ? escapeText(resumeHint(receipt.childThreadId())) : "");
    return PromptRenderer.render(ROOT + "job-completion.md", values).stripTrailing();
  }

  /** 失败/取消的恢复提示：给出保留的 thread_id 与具体的 task(thread_id, prompt) 继续参数。 */
  private static String resumeHint(UUID childThreadId) {
    return PromptRenderer.render(ROOT + "task-resume.md", Map.of("threadId", childThreadId))
        .stripTrailing();
  }

  /** 失败原因缺失或全空白时的明确占位，避免静默空白。 */
  private static String errorOrPlaceholder(String error) {
    return error == null || error.isBlank() ? "(no failure detail produced)" : error;
  }

  /**
   * 生成模型可见的 error 详情：先应用空白回退占位，再按 Unicode code point 截断到 {@link #MAX_ERROR_CODE_POINTS} 以内。
   *
   * <p>截断保留原文前缀原样（含首尾空白），追加英文标记 {@link #TRUNCATION_MARKER} 且标记计入上限； 按 code point 边界切分，不会拆散
   * surrogate pair。未超过上限的详情原样返回。本方法只影响渲染出的模型可见消息，不改变持久化错误正文。
   */
  public static String boundedError(String error) {
    String detail = errorOrPlaceholder(error);
    int codePoints = detail.codePointCount(0, detail.length());
    if (codePoints <= MAX_ERROR_CODE_POINTS) {
      return detail;
    }
    int keep =
        MAX_ERROR_CODE_POINTS - TRUNCATION_MARKER.codePointCount(0, TRUNCATION_MARKER.length());
    int end = detail.offsetByCodePoints(0, keep);
    return detail.substring(0, end) + TRUNCATION_MARKER;
  }

  /**
   * 正文转义：处理 XML 五个预定义实体，并把回车显式编码为字符引用。
   *
   * <p>XML 解析器会把正文中的字面 CR 规范化为 LF，只有字符引用能逐字保留，长报告因此可往返解析。
   */
  private static String escapeText(String value) {
    Objects.requireNonNull(value, "value");
    StringBuilder escaped = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '&' -> escaped.append("&amp;");
        case '<' -> escaped.append("&lt;");
        case '>' -> escaped.append("&gt;");
        case '"' -> escaped.append("&quot;");
        case '\'' -> escaped.append("&apos;");
        case '\r' -> escaped.append("&#13;");
        default -> escaped.append(c);
      }
    }
    return escaped.toString();
  }

  /** 属性值转义：在正文转义基础上编码换行与制表符，避免属性值规范化把空白折叠为空格。 */
  private static String escapeAttribute(String value) {
    Objects.requireNonNull(value, "value");
    StringBuilder escaped = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '\n' -> escaped.append("&#10;");
        case '\t' -> escaped.append("&#9;");
        default -> escaped.append(escapeText(String.valueOf(c)));
      }
    }
    return escaped.toString();
  }
}
