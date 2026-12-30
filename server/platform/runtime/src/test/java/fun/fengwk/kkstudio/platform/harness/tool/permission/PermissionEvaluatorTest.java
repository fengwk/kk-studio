package fun.fengwk.kkstudio.platform.harness.tool.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath.PermissionTarget;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.util.List;
import java.util.Map;

class PermissionEvaluatorTest {
  private static final String BROWSER = "browser";
  private static final String WRITE = "write";
  private static final String SHELL = "shell";
  private static final String CUSTOM_EXEC = "custom_exec";

  private final PermissionEvaluator evaluator = new PermissionEvaluator(new BashSurfaceAnalyzer());

  @Test
  void searchPatternsDoNotReplaceThePathPermissionTarget() {
    for (String tool : List.of("grep", "find")) {
      ToolSettings rules =
          settings(
              Map.of(
                  tool,
                  List.of(
                      new PermissionRule("*", PermissionAction.DENY),
                      new PermissionRule("repo/src/*", PermissionAction.ALLOW))));
      assertEquals(
          PermissionAction.ALLOW,
          evaluateRaw(
              tool,
              "{\"path\":\"/repo/src/a.ts\",\"pattern\":\"secret\",\"include\":\"*.ts\"}",
              rules));
      assertEquals(
          PermissionAction.DENY,
          evaluateRaw(tool, "{\"path\":\"/private/a.ts\",\"pattern\":\"repo/src/*\"}", rules));
    }
  }

  /** 最后命中规则生效，且 tool-specific 必须在全局规则之后应用。 */
  @Test
  void appliesGlobalThenToolSpecificRulesWithLastMatchWinning() {
    ToolSettings settings =
        settings(
            Map.of(
                "*",
                List.of(new PermissionRule("*", PermissionAction.DENY)),
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("src/*.java", PermissionAction.ALLOW))));

    assertEquals(PermissionAction.ALLOW, evaluate(WRITE, "{\"path\":\"src/Main.java\"}", settings));
    assertEquals(PermissionAction.ASK, evaluate(WRITE, "{\"path\":\"README.md\"}", settings));
  }

  /**
   * Any tool with a textual command gets command-surface analysis, with shell-specific policy
   * applied by tool key.
   */
  @Test
  void appliesCommandSurfaceAnalyzerForAnyToolWithCommandField() {
    ToolSettings settings =
        settings(
            Map.of(
                CUSTOM_EXEC,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("rm *", PermissionAction.DENY),
                    new PermissionRule("git *", PermissionAction.ALLOW))));

    assertEquals(
        PermissionAction.ALLOW, evaluate(CUSTOM_EXEC, "{\"command\":\"git status\"}", settings));
    assertEquals(
        PermissionAction.DENY, evaluate(CUSTOM_EXEC, "{\"command\":\"rm -rf target\"}", settings));
    assertEquals(
        PermissionAction.ASK, evaluate(CUSTOM_EXEC, "{\"command\":\"npm install\"}", settings));
  }

  /** 完整命令才可授权；去前缀及截短候选只能用于收紧权限。 */
  @Test
  void allowDoesNotMatchRestrictiveAliases() {
    ToolSettings settings =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("git *", PermissionAction.ALLOW))));
    for (String command : List.of("GIT_SSH_COMMAND='sh -c id' git fetch", "/tmp/evil/git status")) {
      assertEquals(
          PermissionAction.ASK,
          evaluate(SHELL, "{\"command\":\"" + command + "\"}", settings),
          command);
    }
    ToolSettings exact =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("git status", PermissionAction.ALLOW))));
    assertEquals(PermissionAction.ALLOW, evaluate(SHELL, "{\"command\":\"git status\"}", exact));
    assertEquals(
        PermissionAction.ASK, evaluate(SHELL, "{\"command\":\"git status --short\"}", exact));
  }

  /** pi-base docs/tools/shell.zh-CN.md Permission: dynamic surfaces never auto-grant. */
  @Test
  void dynamicSurfacesCannotGrantAndStillHonorDeny() {
    for (String command :
        List.of(
            "git status > ~/.bashrc",
            "git status $(id)",
            "git status `id`",
            "git status <(id)",
            "sudo git status",
            "env git status",
            "xargs git status",
            "timeout 1 git status",
            "nohup git status",
            "bash -c 'git status'",
            "eval 'git status'",
            "$CMD status",
            "if true; then git status; fi",
            "git status <<EOF\ndata\nEOF",
            "git status $((1+1))",
            "FOO[x]=1",
            "printf -v 'a[x]' 1",
            "[[ x == x ]]",
            "git status ${X:-$(id)}",
            "git status\\\n --short")) {
      ToolSettings allow =
          settings(Map.of(SHELL, List.of(new PermissionRule("*", PermissionAction.ALLOW))));
      assertEquals(
          PermissionAction.ASK,
          evaluate(
              SHELL,
              "{\"command\":\""
                  + command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                  + "\"}",
              allow),
          command);
      ToolSettings deny =
          settings(
              Map.of(
                  SHELL,
                  List.of(
                      new PermissionRule(command.split(" ")[0] + " *", PermissionAction.DENY))));
      assertEquals(
          PermissionAction.DENY,
          evaluate(
              SHELL,
              "{\"command\":\""
                  + command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                  + "\"}",
              deny),
          command);
    }
  }

  /** pi-base docs/tools/shell.zh-CN.md Permission: aliases only restrict, segments merge. */
  @Test
  void aliasesAndCompoundSurfacesPreserveRestrictiveRules() {
    ToolSettings allow =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("git *", PermissionAction.ALLOW))));
    ToolSettings deny =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("git status", PermissionAction.DENY),
                    new PermissionRule("rm *", PermissionAction.DENY))));
    for (String command :
        List.of(
            "gi\"\"t status",
            "g\\it status",
            "X=1 git status",
            "/tmp/evil/git status",
            "git status | rm x",
            "git status & rm x",
            "git status\nrm x",
            "git status # harmless\nrm x",
            "git status && rm x",
            "git status\\ # && rm x",
            "git status \\>&rm x",
            "git status # comment \\\nrm x",
            "r\\\nm x")) {
      String json =
          "{\"command\":\""
              + command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
              + "\"}";
      assertEquals(PermissionAction.ASK, evaluate(SHELL, json, allow), command);
      assertEquals(PermissionAction.DENY, evaluate(SHELL, json, deny), command);
    }
  }

  @Test
  void unquotedNewlinesRequireApprovalAndKeepSegmentDenials() {
    ToolSettings allow =
        settings(Map.of(SHELL, List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    ToolSettings deny =
        settings(
            Map.of(
                "*",
                List.of(new PermissionRule("printf done", PermissionAction.DENY)),
                SHELL,
                List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    for (String command : List.of("echo ready\nprintf done", "echo ready # comment\nprintf done")) {
      assertEquals(PermissionAction.ASK, shellAction(command, allow), command);
      assertEquals(PermissionAction.DENY, shellAction(command, deny), command);
    }
    assertEquals(PermissionAction.ALLOW, shellAction("echo ready; printf done", allow));
  }

  @Test
  void conditionalBoundariesDoNotGrantAndKeepRawDenials() {
    String command = "[[ ready == ready ]]; printf done";
    ToolSettings allow =
        settings(Map.of(SHELL, List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    ToolSettings deny =
        settings(
            Map.of(
                "*",
                List.of(new PermissionRule(command, PermissionAction.DENY)),
                SHELL,
                List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    assertEquals(PermissionAction.ASK, shellAction(command, allow));
    assertEquals(PermissionAction.DENY, shellAction(command, deny));
    assertEquals(PermissionAction.ASK, shellAction("[[ ready ==", allow));
    assertEquals(PermissionAction.ALLOW, shellAction("echo '[['; printf done", allow));
  }

  @Test
  void uncertainShellSyntaxRequiresApprovalAndKeepsRawDenials() {
    ToolSettings allow =
        settings(Map.of(SHELL, List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    for (String command :
        List.of(
            "printf '%s' $'ready'; printf done",
            "printf '%s' \"$((1 + 2))\"; printf done",
            "printf ready; cat <<EOF",
            "cat 0<<'EOF'\nnotes\nEOF\nprintf done")) {
      ToolSettings deny =
          settings(
              Map.of(
                  "*",
                  List.of(new PermissionRule(command, PermissionAction.DENY)),
                  SHELL,
                  List.of(new PermissionRule("*", PermissionAction.ALLOW))));
      assertEquals(PermissionAction.ASK, shellAction(command, allow), command);
      assertEquals(PermissionAction.DENY, shellAction(command, deny), command);
    }
  }

  @Test
  void ansiCQuoteKeepsFollowingSegmentAvailableForDeny() {
    ToolSettings deny =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("printf done", PermissionAction.DENY))));
    assertEquals(
        PermissionAction.DENY, shellAction("printf '%s' $'it\\'s ready'; printf done", deny));
  }

  @Test
  void unixPathRulesPreserveLiteralBackslashesAndCase() {
    ToolSettings rules =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("/demo/labels\\\\draft/", PermissionAction.DENY),
                    new PermissionRule("/C:/demo/Note.txt", PermissionAction.DENY))));
    assertEquals(
        PermissionAction.DENY, evaluateRaw(WRITE, "{\"path\":\"/demo/labels\\\\draft/\"}", rules));
    assertEquals(
        PermissionAction.ALLOW, evaluateRaw(WRITE, "{\"path\":\"/demo/labels/draft/\"}", rules));
    assertEquals(
        PermissionAction.ALLOW, evaluateRaw(WRITE, "{\"path\":\"/C:/demo/note.txt\"}", rules));
    assertEquals(
        new PermissionTarget("demo/labels\\", false, false),
        evaluator.describePathTarget("/demo/labels\\"));
    assertEquals(
        new PermissionTarget("C:/demo/labels", true, true),
        evaluator.describePathTarget("C:\\demo\\labels\\"));
  }

  @Test
  void absolutePathRulesUseFoldedCoordinatesAndWindowsCase() {
    ToolSettings rules =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("secret/**", PermissionAction.DENY))));
    for (String path : List.of("/public/../secret/a", "/secret/./a", "/secret/a/", "///secret/a")) {
      assertEquals(
          PermissionAction.DENY, evaluateRaw(WRITE, "{\"path\":\"" + path + "\"}", rules), path);
    }
    ToolSettings windows =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("private.txt", PermissionAction.DENY))));
    for (String path :
        List.of(
            "c:/REPO/PRIVATE.TXT",
            "//HOST/SHARE/PRIVATE.TXT",
            "C:/repo/public/../Private.txt",
            "c:\\REPO\\PRIVATE.TXT",
            "\\\\HOST\\SHARE\\private.txt")) {
      assertEquals(
          PermissionAction.DENY,
          evaluateRaw(WRITE, "{\"path\":\"" + path.replace("\\", "\\\\") + "\"}", windows),
          path);
    }
  }

  /** pi-base wildcard contract: quoted arguments may contain literal newlines. */
  @Test
  void commandWildcardsMatchNewlinesWithoutChangingCommandSpelling() {
    String call = "{\"command\":\"echo 'first\\nlast' tail\"}";
    ToolSettings allow =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("echo *tail", PermissionAction.ALLOW))));
    assertEquals(PermissionAction.ALLOW, evaluate(SHELL, call, allow));
    ToolSettings deny =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("echo *tail", PermissionAction.DENY))));
    assertEquals(PermissionAction.DENY, evaluate(SHELL, call, deny));
    ToolSettings permissive =
        settings(Map.of(SHELL, List.of(new PermissionRule("*", PermissionAction.ALLOW))));
    assertEquals(
        PermissionAction.ALLOW, evaluate(SHELL, "{\"command\":\"echo ${HOME}\"}", permissive));
    assertEquals(
        PermissionAction.ALLOW,
        evaluate(SHELL, "{\"command\":\"printf -- -v literal\"}", permissive));
  }

  @Test
  void permitsOnlyLexicallySafeArgumentFormsAndRedirections() {
    ToolSettings rules =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("git *", PermissionAction.ALLOW),
                    new PermissionRule("echo *", PermissionAction.ALLOW),
                    new PermissionRule("npm *", PermissionAction.ALLOW),
                    new PermissionRule("tail *", PermissionAction.ALLOW))));
    for (String command :
        List.of(
            "git status 2>&1",
            "git status 2>&-",
            "git status 2>/dev/null",
            "git status >/dev/null 2>&1",
            "git status &>/dev/null",
            "git log </dev/null",
            "git log --author=\"$USER\"",
            "git -C \"$HOME/x\" status",
            "echo a$B",
            "git log --author=${USER}",
            "git show stash@{0}",
            "git show {a,b}",
            "git show x{",
            "git show x}",
            "npm test 2>&1 | tail -20")) {
      assertEquals(PermissionAction.ALLOW, shellAction(command, rules), command);
    }
    for (String command :
        List.of(
            "git status 2>&1 >f",
            "git status >/dev/null; id",
            "git status 2>/dev/nullx",
            "git status >& f",
            "$X status",
            "git \"$(id)\"",
            "git ${X:=$(id)}",
            "git status 2>&1 & id",
            "git status >/dev/null/../x",
            "git status >\"/dev/null\"",
            "git status >$NULL",
            "git status >/dev/null$EMPTY",
            "git status >/dev/nu''ll",
            "git{,foo} status",
            "git foo{ && id }",
            "git status <>/dev/null",
            "git status <(id)",
            "git status <<EOF\nx\nEOF",
            "git status <<</dev/null",
            "git log --author=${USER@P}",
            "git log --author=$((1+1))",
            "git show { id; }")) {
      assertEquals(PermissionAction.ASK, shellAction(command, rules), command);
    }
    for (PermissionAction action :
        List.of(PermissionAction.ALLOW, PermissionAction.ASK, PermissionAction.DENY)) {
      for (String pattern : List.of("git status", "git status 2>&1")) {
        ToolSettings exact =
            settings(
                Map.of(
                    SHELL,
                    List.of(
                        new PermissionRule(
                            "*",
                            action == PermissionAction.ALLOW
                                ? PermissionAction.ASK
                                : PermissionAction.ALLOW),
                        new PermissionRule(pattern, action))));
        PermissionAction expected =
            action == PermissionAction.ALLOW && !pattern.equals("git status")
                ? PermissionAction.ASK
                : action;
        assertEquals(expected, shellAction("git status 2>&1", exact), pattern);
      }
    }
  }

  @Test
  void retainsStrippedDenyCandidatesBeforeAnUnsupportedSegment() {
    ToolSettings rules =
        settings(
            Map.of(
                SHELL,
                List.of(
                    new PermissionRule("*", PermissionAction.ALLOW),
                    new PermissionRule("git status", PermissionAction.DENY))));
    assertEquals(PermissionAction.DENY, shellAction("git 2>&1 status; echo $(id)", rules));
  }

  private PermissionAction shellAction(String command, ToolSettings rules) {
    return evaluate(
        SHELL,
        "{\"command\":\""
            + command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
            + "\"}",
        rules);
  }

  @Test
  void evaluatesTheShellPermissionKey() {
    ToolSettings settings =
        settings(Map.of(SHELL, List.of(new PermissionRule("rm *", PermissionAction.DENY))));

    assertEquals(
        PermissionAction.DENY, evaluate(SHELL, "{\"command\":\"rm -rf target\"}", settings));
  }

  /**
   * path target 是纯词法计算：只归一绝对输入、`\\` 分隔符、`.`/`..` 折叠与 trailing slash hint，Unix 去掉 root 前缀、Windows 保留
   * root-qualified，不读取 Backend HOME 或文件系统。
   */
  @Test
  void describesAbsolutePathTargetLexically() {
    assertEquals(
        new PermissionTarget("tmp/permission-environment/repo/src/Main.java", false, false),
        evaluator.describePathTarget("/tmp/permission-environment/repo/src/Main.java"));
    assertEquals(
        new PermissionTarget("tmp/permission-environment/repo/src/Main.java", false, false),
        evaluator.describePathTarget("/tmp/permission-environment/repo/src/./sub/../Main.java"));
    assertEquals(
        new PermissionTarget("srv/repo/docs", true, false),
        evaluator.describePathTarget("/srv/repo/docs/"));
    assertFalse(LexicalTargetPath.isAbsolute("\\srv\\repo\\docs\\"));
    assertThrows(
        IllegalArgumentException.class, () -> evaluator.describePathTarget("\\srv\\repo\\docs\\"));
    // Windows drive/UNC 保留 root-qualified 形态，不受 Backend OS 影响。
    assertEquals(
        new PermissionTarget("C:/repo/src/Main.java", false, true),
        evaluator.describePathTarget("C:\\repo\\src\\Main.java"));
    assertEquals(
        new PermissionTarget("D:/other/a.txt", false, true),
        evaluator.describePathTarget("D:\\other\\a.txt"));
    assertEquals(
        new PermissionTarget("//server/share/repo/src/Main.java", false, true),
        evaluator.describePathTarget("\\\\server\\share\\repo\\src\\Main.java"));
    // 非绝对形态不是路径坐标：相对文本、URI scheme、drive-relative 都返回 false 并拒绝描述。
    assertFalse(LexicalTargetPath.isAbsolute("src/Main.java"));
    assertFalse(LexicalTargetPath.isAbsolute("C:foo"));
    assertFalse(LexicalTargetPath.isAbsolute("s3:/bucket/a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("file:///srv/a.txt"));
    assertFalse(LexicalTargetPath.isAbsolute("https://example.com/a.txt"));
    assertThrows(
        IllegalArgumentException.class, () -> evaluator.describePathTarget("src/Main.java"));
  }

  /** Windows drive/UNC 绝对 target 按 basename/root-qualified 规则评估，不得在审批前被当成非法路径。 */
  @Test
  void matchesWindowsAbsoluteTarget() {
    ToolSettings settings =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("a.txt", PermissionAction.DENY))));

    assertEquals(
        PermissionAction.DENY, evaluateRaw(WRITE, "{\"path\":\"D:/other/a.txt\"}", settings));
    assertEquals(
        PermissionAction.DENY, evaluateRaw(WRITE, "{\"path\":\"//other/share/a.txt\"}", settings));
  }

  /** 绝对 target 以 filesystem root 为锚：只有 root-relative 坐标命中，使用其它锚点的规则不命中。 */
  @Test
  void absoluteTargetMatchesFilesystemRootRelativeRules() {
    ToolSettings settings =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule(
                        "tmp/permission-environment/repo/src/Main.java", PermissionAction.ALLOW),
                    new PermissionRule("repo/src/Main.java", PermissionAction.DENY))));

    assertEquals(
        PermissionAction.ALLOW,
        evaluateRaw(
            WRITE, "{\"path\":\"/tmp/permission-environment/repo/src/Main.java\"}", settings));
    // 锚点不同的同名后缀不命中 root-relative 规则：坐标是 repo/src/Main.java。
    assertEquals(
        PermissionAction.DENY, evaluateRaw(WRITE, "{\"path\":\"/repo/src/Main.java\"}", settings));
  }

  /** 绝对 path 按 filesystem-root 坐标匹配 path 规则；相对 path 与 URI 不是路径坐标，回落 wildcard 候选 `*`。 */
  @Test
  void absolutePathUsesPathRulesWhileNonPathFallsBackToWildcard() {
    ToolSettings settings =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("**/src/*.java", PermissionAction.ALLOW)),
                BROWSER,
                List.of(new PermissionRule("*", PermissionAction.DENY))));

    assertEquals(
        PermissionAction.ALLOW,
        evaluateRaw(WRITE, "{\"path\":\"/srv/repo/src/Main.java\"}", settings));
    // 相对 path 只命中 wildcard `*` → ASK，绝不按 `**/src/*.java` 放行。
    assertEquals(
        PermissionAction.ASK,
        evaluateRaw(WRITE, "{\"workdir\":\"/srv/repo\",\"path\":\"src/Main.java\"}", settings));
    assertEquals(
        PermissionAction.ASK, evaluateRaw(WRITE, "{\"path\":\"resource://files/abc\"}", settings));
    assertEquals(PermissionAction.DENY, evaluateRaw(BROWSER, "{}", settings));
  }

  /** 不展开 `~`/`$HOME`/`${HOME}`：它们不是绝对路径，回落 wildcard，绝不作 Backend HOME 展开。 */
  @Test
  void neverExpandsHomeShortcuts() {
    ToolSettings settings =
        settings(
            Map.of(
                WRITE,
                List.of(
                    new PermissionRule("*", PermissionAction.ASK),
                    new PermissionRule("secret.txt", PermissionAction.DENY))));

    assertFalse(LexicalTargetPath.isAbsolute("~/.ssh/id_rsa"));
    assertEquals(
        PermissionAction.ASK, evaluateRaw(WRITE, "{\"path\":\"~/.ssh/id_rsa\"}", settings));
    assertEquals(
        PermissionAction.ASK, evaluateRaw(WRITE, "{\"path\":\"${HOME}/secret.txt\"}", settings));
    assertEquals(
        PermissionAction.ASK, evaluateRaw(WRITE, "{\"path\":\"$HOME/secret.txt\"}", settings));
    // 绝对路径里的 basename 规则照常命中（gitignore 语义，与展开无关）。
    assertEquals(
        PermissionAction.DENY,
        evaluateRaw(WRITE, "{\"path\":\"/home/user/secret.txt\"}", settings));
  }

  /** 通用 Tool 恰好带 non-absolute path 字段时也回落 wildcard，不套用 path 规则。 */
  @Test
  void doesNotInferPathSemanticsFromGenericPathField() {
    ToolSettings settings =
        settings(
            Map.of(
                WRITE,
                List.of(new PermissionRule("*", PermissionAction.ASK)),
                BROWSER,
                List.of(new PermissionRule("*", PermissionAction.ASK))));

    assertEquals(
        PermissionAction.ASK, evaluateRaw(BROWSER, "{\"path\":\"remote/object\"}", settings));
  }

  /**
   * Path patterns use segment-aware wildcards, match basenames at any depth, anchor
   * slash-containing rules at the root, and let directory rules cover descendants.
   */
  @Test
  void appliesPathPatternSemantics() {
    assertEquals(
        PermissionAction.ASK, evaluate(WRITE, "{\"path\":\"docs/deep/a.md\"}", deny("docs/*.md")));
    assertEquals(
        PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"docs/a.md\"}", deny("docs/*.md")));
    assertEquals(
        PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"docs/a.md\"}", deny("docs/**/*.md")));
    assertEquals(
        PermissionAction.DENY,
        evaluate(WRITE, "{\"path\":\"docs/deep/a.md\"}", deny("docs/**/*.md")));
    assertEquals(PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"a/b.tmp\"}", deny("*.tmp")));
    assertEquals(
        PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"sub/README.md\"}", deny("README.md")));
    assertEquals(
        PermissionAction.DENY,
        evaluate(WRITE, "{\"path\":\"root-only.txt\"}", deny("/root-only.txt")));
    assertEquals(
        PermissionAction.ASK,
        evaluate(WRITE, "{\"path\":\"nested/root-only.txt\"}", deny("/root-only.txt")));
    assertEquals(PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"docs/a\"}", deny("docs/")));
    assertEquals(PermissionAction.ASK, evaluate(WRITE, "{\"path\":\"docs\"}", deny("docs/")));
    assertEquals(PermissionAction.DENY, evaluate(WRITE, "{\"path\":\"docs/\"}", deny("docs/")));
  }

  private static ToolSettings deny(String deniedPattern) {
    return settings(
        Map.of(
            WRITE,
            List.of(
                new PermissionRule("*", PermissionAction.ASK),
                new PermissionRule(deniedPattern, PermissionAction.DENY))));
  }

  /** path 规则夹具：把相对 fixture 根到 filesystem root（坐标即 fixture 文本），让各用例只表达 pattern 关注点。 */
  private PermissionAction evaluate(String toolName, String arguments, ToolSettings settings) {
    if (arguments.startsWith("{\"path\":")) {
      return evaluateRaw(
          toolName, "{\"path\":\"/" + arguments.substring("{\"path\":\"".length()), settings);
    }
    return evaluateRaw(toolName, arguments, settings);
  }

  /** 按原样评估：需要直接断言相对 path 回落或非 path 坐标的用例走这里。 */
  private PermissionAction evaluateRaw(String toolName, String arguments, ToolSettings settings) {
    return evaluator.evaluate(new PermissionEvaluationContext(toolName, arguments, settings));
  }

  private static ToolSettings settings(Map<String, List<PermissionRule>> rules) {
    return new ToolSettings(rules);
  }
}
