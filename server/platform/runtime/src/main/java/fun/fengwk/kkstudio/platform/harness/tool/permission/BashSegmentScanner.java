package fun.fengwk.kkstudio.platform.harness.tool.permission;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 顶层命令段扫描：切分确定性的静态命令段，并在遇到无法静态确定的语法时给出放弃原因。
 *
 * <p>扫描只做词法判定，不启动 Shell、不展开变量。引号、转义、括号深度、顶层控制运算符与 heredoc 边界都在这里处理；命令替换、进程替换、 未匹配的闭合符号与未闭合结构会返回
 * {@code unsupported}，由权限层按完整原命令保守判定。
 *
 * <p>放弃时报告的段列表只包含此刻已完成的段：结构未闭合时当前未完成的段不会被补入，保证调用方看到的是“能被静态确认的部分”。
 */
final class BashSegmentScanner {

  private BashSegmentScanner() {}

  /** 段可用于匹配拒绝规则；边界可识别不代表整条命令可静态授权。 */
  record ScanResult(List<String> segments, String reason, boolean requiresRawApproval) {}

  static ScanResult scan(String input) {
    List<String> segments = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    Quote quote = null;
    int parenDepth = 0;
    boolean inConditional = false;
    boolean inComment = false;
    boolean requiresRawApproval = false;
    List<BashHeredoc.PendingHeredoc> pendingHeredocs = new ArrayList<>();

    for (int i = 0; i < input.length(); i++) {
      char ch = input.charAt(i);
      Character next = i + 1 < input.length() ? input.charAt(i + 1) : null;

      // 即使换行已被分段或注释处理消耗，也不能将整条输入静态授权。
      if (ch == '\n' && quote == null) {
        requiresRawApproval = true;
      }
      if (inComment) {
        if (ch == '\n') {
          inComment = false;
          if (parenDepth == 0 && !inConditional) {
            pushCurrent(segments, current, pendingHeredocs);
            BashHeredoc.ConsumeResult consumed =
                BashHeredoc.consumePending(input, i, segments, pendingHeredocs);
            if (consumed.reason() != null) {
              return unsupported(consumed.reason(), segments);
            }
            i = consumed.nextIndex() - 1;
          } else {
            current.append('\n');
          }
        }
        continue;
      }

      if (quote == Quote.SINGLE) {
        current.append(ch);
        if (ch == '\'') {
          quote = null;
        }
        continue;
      }
      if (quote == Quote.DOUBLE) {
        if (ch == '\\' && next != null && next == '\n') {
          i++;
          continue;
        }
        current.append(ch);
        if (ch == '\\' && next != null && BashExecutableToken.isDoubleQuoteEscape(next)) {
          current.append(next);
          i++;
          continue;
        }
        if (BashCommandText.isCommandSubstitutionStart(input, i) || ch == '`') {
          return unsupported("command_substitution", segments);
        }
        if (input.startsWith("$((", i)) {
          requiresRawApproval = true;
        }
        if (ch == '"') {
          quote = null;
        }
        continue;
      }

      if (ch == '#' && BashCommandText.isCommentStart(current)) {
        inComment = true;
        continue;
      }
      if (ch == '\\' && next != null && next == '\n') {
        i++;
        continue;
      }
      if (ch == '\\') {
        if (next == null) {
          return unsupported("trailing_escape", segments);
        }
        current.append(ch).append(next);
        i++;
        continue;
      }
      if (input.startsWith("$'", i)) {
        int end = BashCommandText.ansiCQuoteEnd(input, i);
        if (end < 0) {
          return unsupported("unclosed_ansi_c_quote", segments);
        }
        requiresRawApproval = true;
        current.append(input, i, end + 1);
        i = end;
        continue;
      }
      if (ch == '\'') {
        quote = Quote.SINGLE;
        current.append(ch);
        continue;
      }
      if (ch == '"') {
        quote = Quote.DOUBLE;
        current.append(ch);
        continue;
      }
      if (BashCommandText.isCommandSubstitutionStart(input, i) || ch == '`') {
        return unsupported("command_substitution", segments);
      }
      if (input.startsWith("$((", i)) {
        requiresRawApproval = true;
      }
      if ((ch == '<' || ch == '>') && next != null && next == '(') {
        return unsupported("process_substitution", segments);
      }
      if (!inConditional
          && ch == '['
          && current.chars().allMatch(c -> c == ' ' || c == '\t')
          && BashCommandText.startsMarker(input, i, "[[")) {
        inConditional = true;
        // 只识别边界，不验证条件表达式语法；保留原文及后续分段供 DENY 匹配。
        requiresRawApproval = true;
        current.append("[[");
        i++;
        continue;
      }
      if (inConditional
          && parenDepth == 0
          && ch == ']'
          && BashCommandText.isCommentStart(current)
          && BashCommandText.startsMarker(input, i, "]]")) {
        inConditional = false;
        current.append("]]");
        i++;
        continue;
      }
      if (ch == '(') {
        parenDepth++;
        current.append(ch);
        continue;
      }
      if (ch == ')') {
        if (parenDepth == 0) {
          return unsupported("unmatched_closing_paren", segments);
        }
        parenDepth--;
        current.append(ch);
        continue;
      }
      if (parenDepth == 0 && !inConditional) {
        int redirectionLength = redirectionOperatorLength(input, i);
        if (redirectionLength > 0) {
          current.append(input, i, i + redirectionLength);
          i += redirectionLength - 1;
          continue;
        }
        int operatorLength = topLevelOperatorLength(input, i);
        if (operatorLength > 0) {
          pushCurrent(segments, current, pendingHeredocs);
          if (ch == '\n' && !pendingHeredocs.isEmpty()) {
            BashHeredoc.ConsumeResult consumed =
                BashHeredoc.consumePending(input, i, segments, pendingHeredocs);
            if (consumed.reason() != null) {
              return unsupported(consumed.reason(), segments);
            }
            i = consumed.nextIndex() - 1;
            continue;
          }
          i += operatorLength - 1;
          continue;
        }
      }
      current.append(ch);
    }

    if (quote != null) {
      return unsupported("unclosed_" + quote.name().toLowerCase(Locale.ROOT) + "_quote", segments);
    }
    if (parenDepth > 0) {
      return unsupported("unclosed_paren", segments);
    }
    if (inConditional) {
      return unsupported("unclosed_double_bracket", segments);
    }
    pushCurrent(segments, current, pendingHeredocs);
    if (!pendingHeredocs.isEmpty()) {
      return unsupported("unterminated_heredoc", segments);
    }
    return new ScanResult(List.copyOf(segments), null, requiresRawApproval);
  }

  private static ScanResult unsupported(String reason, List<String> segments) {
    return new ScanResult(List.copyOf(segments), reason, true);
  }

  private static void pushCurrent(
      List<String> segments,
      StringBuilder current,
      List<BashHeredoc.PendingHeredoc> pendingHeredocs) {
    String trimmed = current.toString().trim();
    current.setLength(0);
    if (trimmed.isEmpty()) {
      return;
    }
    List<BashHeredoc.HeredocDelimiter> delimiters = BashHeredoc.extractDelimiters(trimmed);
    int segmentIndex = segments.size();
    segments.add(trimmed);
    if (!delimiters.isEmpty()) {
      pendingHeredocs.add(new BashHeredoc.PendingHeredoc(segmentIndex, delimiters));
    }
  }

  /** 先整体消费可能与控制运算符重叠的重定向；是否可授权仍由权限层判断。 */
  private static int redirectionOperatorLength(String input, int index) {
    for (String operator : List.of("&>>", "<<<", "<<-", "&>", ">&", "<&", ">|", ">>", "<<", "<>")) {
      if (input.startsWith(operator, index)) {
        return operator.length();
      }
    }
    return 0;
  }

  private static int topLevelOperatorLength(String input, int index) {
    char ch = input.charAt(index);
    Character next = index + 1 < input.length() ? input.charAt(index + 1) : null;
    if (ch == '&' && next != null && next == '&') {
      return 2;
    }
    if (ch == '&') {
      return 1;
    }
    if (ch == '|' && next != null && (next == '|' || next == '&')) {
      return 2;
    }
    return ch == '|' || ch == ';' || ch == '\n' ? 1 : 0;
  }
}
