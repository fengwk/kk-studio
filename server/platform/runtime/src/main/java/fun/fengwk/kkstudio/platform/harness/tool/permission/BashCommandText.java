package fun.fengwk.kkstudio.platform.harness.tool.permission;

/** 命令文本的归一化与位置判定：三个扫描器共用同一套预处理，避免各自复制转义/续行规则。 */
final class BashCommandText {

  private BashCommandText() {}

  /** 保留 Shell 原文；续行必须在扫描器的引号和注释状态中处理。 */
  static String normalize(String command) {
    if (command == null) {
      throw new IllegalArgumentException("command must not be null");
    }
    return command;
  }

  /** {@code $(} 才是命令替换；{@code $((} 是算术展开，不属于替换起点。 */
  static boolean isCommandSubstitutionStart(String value, int index) {
    return index + 1 < value.length()
        && value.charAt(index) == '$'
        && value.charAt(index + 1) == '('
        && (index + 2 >= value.length() || value.charAt(index + 2) != '(');
  }

  /** 查找已识别的 ANSI-C 引号的末尾，只跳过转义，不解码内容。 */
  static int ansiCQuoteEnd(String input, int start) {
    for (int i = start + 2; i < input.length(); i++) {
      char ch = input.charAt(i);
      if (ch == '\\') {
        i++;
      } else if (ch == '\'') {
        return i;
      }
    }
    return -1;
  }

  /** heredoc 正文是否含会被 Shell 展开的命令替换（含反引号）。 */
  static boolean hasExpandableCommandSubstitution(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '\\' && i + 1 < value.length()) {
        i++;
      } else if (isCommandSubstitutionStart(value, i) || ch == '`') {
        return true;
      }
    }
    return false;
  }

  /** 调用方先确认词首且未被引号或转义保护。 */
  static boolean startsMarker(String input, int index, String marker) {
    int end = index + marker.length();
    return input.startsWith(marker, index)
        && (end == input.length() || " \t\n;&|<>()".indexOf(input.charAt(end)) >= 0);
  }

  /** {@code #} 只有在词首或空白之后才开始注释。 */
  static boolean isCommentStart(CharSequence current) {
    if (current.isEmpty()) {
      return true;
    }
    int end = current.length() - 1;
    char last = current.charAt(end);
    if (last != ' ' && last != '\t' && last != '\n') {
      return false;
    }
    int backslashes = 0;
    for (int i = end - 1; i >= 0 && current.charAt(i) == '\\'; i--) {
      backslashes++;
    }
    return backslashes % 2 == 0;
  }
}
