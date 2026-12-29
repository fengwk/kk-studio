package fun.fengwk.kkstudio.platform.harness.tool.permission;

/** 只剥离静态描述符复制和字面 /dev/null 重定向；不展开目标、不解释 Shell。 */
final class BashSafeRedirections {
  private BashSafeRedirections() {}

  /** 不安全或不支持的重定向返回 null；其他命令保留原文。 */
  static String strip(String segment) {
    StringBuilder text = new StringBuilder();
    char quote = 0;
    boolean changed = false;
    for (int i = 0; i < segment.length(); i++) {
      char ch = segment.charAt(i);
      if (quote != 0) {
        text.append(ch);
        if (ch == '\\'
            && quote == '"'
            && i + 1 < segment.length()
            && BashExecutableToken.isDoubleQuoteEscape(segment.charAt(i + 1))) {
          text.append(segment.charAt(++i));
        } else if (ch == quote) {
          quote = 0;
        }
        continue;
      }
      if (ch == '\\' && i + 1 < segment.length()) {
        text.append(ch).append(segment.charAt(++i));
        continue;
      }
      if (ch == '\'' || ch == '"') {
        quote = ch;
        text.append(ch);
        continue;
      }
      boolean combined = ch == '&' && i + 1 < segment.length() && segment.charAt(i + 1) == '>';
      if (ch != '<' && ch != '>' && !combined) {
        text.append(ch);
        continue;
      }
      int word = text.length();
      while (word > 0 && text.charAt(word - 1) != ' ' && text.charAt(word - 1) != '\t') {
        word--;
      }
      boolean fd = word < text.length();
      for (int k = word; k < text.length(); k++) {
        fd &= digit(text.charAt(k));
      }
      if (fd) {
        text.setLength(word);
      }
      int cursor = i + (combined ? 2 : 1);
      boolean duplicate =
          !combined && ch == '>' && cursor < segment.length() && segment.charAt(cursor) == '&';
      if (duplicate) {
        if (!fd) {
          return null;
        }
        cursor++;
      } else if (cursor < segment.length()
          && (segment.charAt(cursor) == '>' || segment.charAt(cursor) == '|')
          && (ch == '>' || combined)) {
        cursor++;
      }
      if (cursor < segment.length()
          && (segment.charAt(cursor) == '<'
              || segment.charAt(cursor) == '>'
              || segment.charAt(cursor) == '(')) {
        return null;
      }
      while (cursor < segment.length()
          && (segment.charAt(cursor) == ' ' || segment.charAt(cursor) == '\t')) {
        cursor++;
      }
      int start = cursor;
      while (cursor < segment.length() && " \t\n<>&|;".indexOf(segment.charAt(cursor)) < 0) {
        cursor++;
      }
      String target = segment.substring(start, cursor);
      if (duplicate) {
        if (!target.equals("-")
            && (target.isEmpty() || !target.chars().allMatch(c -> c >= '0' && c <= '9'))) {
          return null;
        }
      } else if (!target.equals("/dev/null")) {
        return null;
      }
      changed = true;
      text.append(' ');
      i = cursor - 1;
    }
    return changed ? String.join(" ", BashTokenizer.tokenize(text.toString())) : segment;
  }

  private static boolean digit(char ch) {
    return ch >= '0' && ch <= '9';
  }
}
