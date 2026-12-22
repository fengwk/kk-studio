package fun.fengwk.kkstudio.platform.harness.tool.permission;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 基于有序规则的 Tool permission evaluator。文件工具的 {@code path} 是绝对路径，path target 按 filesystem-root 坐标（Unix
 * 去掉 root 前缀，Windows 保留 root-qualified）交给 path pattern 匹配器；Bash/普通 command 候选仍使用简单
 * wildcard。这里只生成策略候选，不承担真实路径与符号链接安全。
 *
 * <p>其他非绝对 {@code path} 回落 wildcard 规则。路径合法性由执行方判定。
 */
public final class PermissionEvaluator {
  private final BashSurfaceAnalyzer bashAnalyzer;
  private final PermissionPathMatcher pathMatcher;

  public PermissionEvaluator(BashSurfaceAnalyzer bashAnalyzer) {
    this.bashAnalyzer = Objects.requireNonNull(bashAnalyzer, "bashAnalyzer");
    this.pathMatcher = new PermissionPathMatcher();
  }

  /** 按调用方冻结的权限上下文评估 Tool 调用，返回最终 action。 */
  public PermissionAction evaluate(PermissionEvaluationContext context) {
    JsonNode input = readArguments(context.argumentsJson());
    if (input.path("command").isString()) {
      return evaluateBash(input.path("command").asText(), context.settings(), context.toolName());
    }
    if (isAbsolutePathTarget(input.path("path"))) {
      return evaluatePathRules(
          describePathTarget(input.path("path").asText()), context.settings(), context.toolName());
    }
    return evaluateWildcardRules(describeCandidates(input), context.settings(), context.toolName());
  }

  /** 绝对宿主文件路径参与路径规则；其他 URI 和相对文本不作为路径坐标。 */
  private static boolean isAbsolutePathTarget(JsonNode pathNode) {
    return pathNode.isString()
        && !pathNode.asText().trim().isEmpty()
        && LexicalTargetPath.isAbsolute(pathNode.asText());
  }

  /**
   * 把绝对 {@code path} 词法解析为 filesystem-root 匹配坐标：Unix 去掉 {@code /} 前缀，Windows drive/UNC 保留
   * root-qualified；全程不读取 Backend cwd/HOME。
   */
  PathTarget describePathTarget(String rawPath) {
    boolean directory = rawPath.endsWith("/") || rawPath.endsWith("\\");
    return new PathTarget(LexicalTargetPath.permissionCoordinate(rawPath), directory);
  }

  List<String> describeCandidates(JsonNode input) {
    if (input.path("command").isString()) {
      String command = input.path("command").asText().trim();
      return List.of(command.isEmpty() ? "<missing-command>" : command);
    }
    return List.of("*");
  }

  private PermissionAction evaluatePathRules(
      PathTarget target, ToolSettings settings, String toolName) {
    PermissionAction action = PermissionAction.ALLOW;
    List<List<PermissionRule>> rulesets =
        List.of(settings.globalRules(), settings.rulesFor(toolName));
    for (List<PermissionRule> rules : rulesets) {
      for (PermissionRule rule : rules) {
        if (pathMatcher.matches(rule.pattern(), target)) {
          action = rule.action();
        }
      }
    }
    return action;
  }

  private PermissionAction evaluateBash(String command, ToolSettings settings, String toolName) {
    BashSurfaceAnalyzer.Analysis analysis = bashAnalyzer.analyze(command);
    if (!analysis.supported() || bashAnalyzer.requiresRawApproval(command)) {
      List<String> candidates = new ArrayList<>(bashAnalyzer.buildCandidates(command));
      for (String segment : analysis.segments()) {
        candidates.addAll(bashAnalyzer.buildCandidates(segment));
        String canonical = BashSafeRedirections.strip(segment);
        if (canonical != null) {
          candidates.addAll(bashAnalyzer.buildCandidates(canonical));
        }
      }
      for (List<PermissionRule> rules :
          List.of(settings.globalRules(), settings.rulesFor(toolName))) {
        for (PermissionRule rule : rules) {
          if (rule.action() == PermissionAction.DENY
              && candidates.stream()
                  .anyMatch(candidate -> wildcardMatches(rule.pattern(), candidate))) {
            return PermissionAction.DENY;
          }
        }
      }
      return PermissionAction.ASK;
    }
    if (analysis.segments().isEmpty()) {
      return evaluateWildcardRules(List.of(command), settings, toolName);
    }
    PermissionAction action = PermissionAction.ALLOW;
    for (String segment : analysis.segments()) {
      PermissionAction next = evaluateCommandRules(segment, settings, toolName);
      if (next == PermissionAction.ALLOW && bashAnalyzer.requiresApproval(segment)) {
        next = PermissionAction.ASK;
      }
      if (next == PermissionAction.DENY) {
        return PermissionAction.DENY;
      }
      if (next == PermissionAction.ASK) {
        action = PermissionAction.ASK;
      }
    }
    return action;
  }

  private PermissionAction evaluateCommandRules(
      String segment, ToolSettings settings, String toolName) {
    List<String> restrictiveCandidates = new ArrayList<>(bashAnalyzer.buildCandidates(segment));
    String canonical = BashSafeRedirections.strip(segment);
    if (canonical != null) {
      restrictiveCandidates.addAll(bashAnalyzer.buildCandidates(canonical));
    }
    PermissionAction action = PermissionAction.ALLOW;
    for (List<PermissionRule> rules :
        List.of(settings.globalRules(), settings.rulesFor(toolName))) {
      for (PermissionRule rule : rules) {
        List<String> candidates =
            rule.action() == PermissionAction.ALLOW
                ? (canonical == null ? List.of() : List.of(canonical))
                : restrictiveCandidates;
        if (candidates.stream().anyMatch(candidate -> wildcardMatches(rule.pattern(), candidate))) {
          action = rule.action();
        }
      }
    }
    return action;
  }

  private PermissionAction evaluateWildcardRules(
      List<String> candidates, ToolSettings settings, String toolName) {
    PermissionAction action = PermissionAction.ALLOW;
    List<List<PermissionRule>> rulesets =
        List.of(settings.globalRules(), settings.rulesFor(toolName));
    for (List<PermissionRule> rules : rulesets) {
      for (PermissionRule rule : rules) {
        if (candidates.stream().anyMatch(candidate -> wildcardMatches(rule.pattern(), candidate))) {
          action = rule.action();
        }
      }
    }
    return action;
  }

  private static JsonNode readArguments(String argumentsJson) {
    JsonNode node = JsonValues.readTree(argumentsJson);
    if (!node.isObject()) {
      throw new IllegalArgumentException("tool arguments must be a JSON object");
    }
    return node;
  }

  private boolean wildcardMatches(String pattern, String candidate) {
    String normalizedPattern = pattern.trim();
    String normalizedCandidate = candidate.trim();
    StringBuilder regex = new StringBuilder("^");
    for (int i = 0; i < normalizedPattern.length(); i++) {
      char ch = normalizedPattern.charAt(i);
      if (ch == '*') {
        regex.append(".*");
      } else if (ch == '?') {
        regex.append('.');
      } else {
        regex.append(Pattern.quote(String.valueOf(ch)));
      }
    }
    regex.append('$');
    return Pattern.compile(regex.toString(), Pattern.DOTALL).matcher(normalizedCandidate).matches();
  }

  /** 单次调用绝对 {@code path} 的 filesystem-root 匹配坐标与 raw path 末尾分隔符表达的 directory hint。 */
  record PathTarget(String posixPath, boolean directory) {}
}
