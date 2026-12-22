package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 将 ThreadJoinReceipt 渲染为父 Thread 接收的 subagent completion XML 消息。
 *
 * <p>外层为 {@code <subagent_result>}（含 {@code thread_id}、{@code agent}、{@code state} 属性），
 * 内部依次为历史提示词说明、{@code <task>} 本次任务原文与 {@code <result>} 结果； 失败/取消时分离 {@code <error>} 与 {@code
 * <partial_result>}。
 *
 * <p>属性值与正文均执行标准 XML 转义，确保输出中的特殊字符不会闭合或逃逸标签；说明文字中的 {@code <task>} 同样以实体形式写出，保证整封信封可被标准 XML
 * 解析器逐字往返解析。
 *
 * <p>仅失败/取消的 {@code <error>} 详情在渲染为模型可见消息时按 Unicode code point 截断到 {@link #MAX_ERROR_CODE_POINTS}
 * 以内（含截断标记）；prompt、报告与 partial_result 完整保留，持久化错误正文也不受本截断影响。
 */
public final class ThreadJoinCompletionRenderer {

  /** 失败/取消 error 详情在模型可见消息中允许的最大 Unicode code point 数（含截断标记）。 */
  private static final int MAX_ERROR_CODE_POINTS = 1000;

  /** 英文截断标记；计入 {@link #MAX_ERROR_CODE_POINTS}。 */
  public static final String TRUNCATION_MARKER = " [TRUNCATED]";

  private static final String ROOT = "fun/fengwk/kkstudio/harness/prompts/messages/";

  private ThreadJoinCompletionRenderer() {}

  public static String render(JobReceipt receipt) {
    return PromptRenderer.render(
            ROOT + "job-completion.md",
            Map.of(
                "hasReport",
                receipt.report() != null && !receipt.report().isEmpty(),
                "hasError",
                receipt.error() != null && !receipt.error().isEmpty(),
                "id",
                escapeAttribute(receipt.jobId()),
                "title",
                escapeText(receipt.title()),
                "kind",
                escapeAttribute(receipt.kind().name()),
                "status",
                escapeAttribute(receipt.status().name()),
                "report",
                receipt.report() == null ? "" : escapeText(receipt.report()),
                "error",
                receipt.error() == null ? "" : escapeText(receipt.error())))
        .stripTrailing();
  }

  /**
   * 渲染一个完整的结果凭据为 completion XML 消息。
   *
   * @param receipt 结果凭据，不能为 null
   * @return 渲染后的 XML 字符串
   */
  public static String render(ThreadJoinReceipt receipt) {
    Objects.requireNonNull(receipt, "receipt");
    return render(
        receipt.childThreadId(),
        receipt.agent(),
        receipt.outcome(),
        receipt.prompt(),
        receipt.report(),
        receipt.partialResult(),
        receipt.error());
  }

  /**
   * 渲染子线程委派结果为 completion XML 消息。
   *
   * @param childThreadId 子 Thread UUID
   * @param agent 本次执行的目标 Agent 名
   * @param outcome 终态
   * @param prompt 本次任务的完整 prompt 原文
   * @param report 完成时的报告（COMPLETED 必填，空白回退为明确占位）
   * @param partialResult 失败/取消时的部分结果（可为 null）
   * @param error 失败/取消时的错误（ERROR/CANCELLED 必填，空白回退为明确占位）
   * @return 渲染后的 XML 字符串
   */
  public static String render(
      UUID childThreadId,
      String agent,
      ThreadJoinOutcome outcome,
      String prompt,
      String report,
      String partialResult,
      String error) {
    Objects.requireNonNull(childThreadId, "childThreadId");
    Objects.requireNonNull(outcome, "outcome");
    requireText(agent, "agent");
    requireText(prompt, "prompt");
    return PromptRenderer.render(
            ROOT + "task-completion.md",
            Map.of(
                "threadId", escapeAttribute(childThreadId.toString()),
                "agent", escapeAttribute(agent),
                "state", escapeAttribute(outcome.wireName()),
                "prompt", escapeText(prompt),
                "completed", outcome == ThreadJoinOutcome.COMPLETED,
                "result", escapeText(reportOrPlaceholder(report)),
                "error", escapeText(boundedError(error)),
                "hasPartial", partialResult != null && !partialResult.isBlank(),
                "partial", partialResult == null ? "" : escapeText(partialResult),
                "resume", escapeText(resumeHint(childThreadId, agent))))
        .stripTrailing();
  }

  /** 失败/取消的恢复提示：给出保留的 thread_id 与具体的 task(thread_id, subagent_type, prompt) 继续参数。 */
  public static String resumeHint(UUID childThreadId, String agent) {
    Objects.requireNonNull(childThreadId, "childThreadId");
    requireText(agent, "agent");
    return PromptRenderer.render(
            ROOT + "task-resume.md", Map.of("threadId", childThreadId, "agent", agent))
        .stripTrailing();
  }

  /** 完成报告缺失或全空白时的明确占位，避免静默空白。 */
  private static String reportOrPlaceholder(String report) {
    return report == null || report.isBlank() ? "(no textual report produced)" : report;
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
   * <p>XML 解析器会把正文中的字面 CR 规范化为 LF，只有字符引用能逐字保留，长 prompt 与结果因此可往返解析。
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

  private static void requireText(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " must not be blank");
    }
  }
}
