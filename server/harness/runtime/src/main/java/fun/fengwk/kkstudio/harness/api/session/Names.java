package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Harness 名称（Session / Thread 显示名）的集中规范化工具，Spring-free 的纯字符串工具。
 *
 * <p>所有手工名称与构造器入参统一经 {@link #normalize}：先把任意 Unicode 空白折叠为单个空格、再去掉首尾空格；结果必须非空且至多 {@value
 * #MAX_CODE_POINTS} 个 Unicode 码点，超长直接抛 {@link IllegalArgumentException}（不截断，长度非法是调用方错误）。
 */
public final class Names {

  /**
   * Session / Thread 手工名称的码点上限（与 {@code harness_session.title} / {@code harness_thread.name} 的
   * varchar(256) 一致）。
   */
  public static final int MAX_CODE_POINTS = 256;

  private static final String ROOT_THREAD_NAME = "main";

  /** 任意 Unicode whitespace 的连续段（与 trim 的空白定义一致的折叠单位）。 */
  private static final Pattern UNICODE_WHITESPACE_RUNS =
      Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

  private Names() {}

  /**
   * 规范化并校验名称：把任意 Unicode 空白折叠为单空格（先折叠再去首尾，避免 NBSP 等残留），结果必须非空且至多 {@value #MAX_CODE_POINTS} 个
   * Unicode 码点；超过上限抛 {@link IllegalArgumentException}，绝不截断。
   *
   * @param name 原始名称，不能为 null
   * @return 规范化后的单行名称（非空、无首尾空白）
   */
  public static String normalize(String name) {
    Objects.requireNonNull(name, "name");
    String collapsed = collapseWhitespace(name);
    if (collapsed.isEmpty()) {
      throw new IllegalArgumentException("name must not be blank");
    }
    if (collapsed.codePointCount(0, collapsed.length()) > MAX_CODE_POINTS) {
      throw new IllegalArgumentException(
          "name must not exceed " + MAX_CODE_POINTS + " Unicode code points");
    }
    return collapsed;
  }

  /** 新创建 Thread 的 ROOT Thread 固定名称。 */
  public static String rootThreadName() {
    return ROOT_THREAD_NAME;
  }

  /** 折叠任意 Unicode 空白为单空格后去掉首尾空格；结果可能为空串（调用方决定空串语义）。 */
  private static String collapseWhitespace(String value) {
    String collapsed = UNICODE_WHITESPACE_RUNS.matcher(value).replaceAll(" ");
    int begin = 0;
    int end = collapsed.length();
    while (begin < end && collapsed.charAt(begin) == ' ') {
      begin++;
    }
    while (end > begin && collapsed.charAt(end - 1) == ' ') {
      end--;
    }
    return collapsed.substring(begin, end);
  }
}
