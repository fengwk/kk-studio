package fun.fengwk.kkstudio.platform.catalog.skill;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 仓库地址与分支的规范化边界：产出的值才允许进入 Git 命令参数。 */
record SkillSourceAddress(String host, int port, String url) {

  private static final int MAX_INPUT_LENGTH = 2048;
  private static final int MAX_BRANCH_BYTES = 255;
  private static final int HTTPS_PORT = 443;
  private static final String HOST = "([A-Za-z0-9.-]{1,253})";
  private static final String SEGMENT = "[A-Za-z0-9._~-]++";
  private static final Pattern SHORTHAND = Pattern.compile("(" + SEGMENT + "/" + SEGMENT + ")");
  private static final Pattern HTTPS =
      Pattern.compile("(?i:https)://" + HOST + "(?::([0-9]{1,5}))?/((?:" + SEGMENT + "/?)++)");
  private static final Pattern SCP =
      Pattern.compile("git@" + HOST + ":(" + SEGMENT + "(?:/" + SEGMENT + ")++)");
  private static final Pattern SSH =
      Pattern.compile("(?i:ssh)://git@" + HOST + "/(" + SEGMENT + "(?:/" + SEGMENT + ")++)");
  // 末段必须以字母开头：curl 会把数字或 0x 形式的主机当成 IPv4 地址，从而绕过按主机名固定的解析结果。
  private static final Pattern DNS_NAME =
      Pattern.compile(
          "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
  private static final Pattern COMMIT = Pattern.compile("[0-9a-fA-F]{40}");

  static SkillSourceAddress parse(String input) {
    if (input == null || input.isEmpty() || input.length() > MAX_INPUT_LENGTH) {
      throw invalidRepository();
    }
    Matcher matcher = SHORTHAND.matcher(input);
    if (matcher.matches()) {
      return create("github.com", HTTPS_PORT, matcher.group(1));
    }
    matcher = HTTPS.matcher(input);
    if (matcher.matches()) {
      int port = matcher.group(2) == null ? HTTPS_PORT : Integer.parseInt(matcher.group(2));
      return create(matcher.group(1), port, matcher.group(3));
    }
    for (Pattern pattern : new Pattern[] {SCP, SSH}) {
      matcher = pattern.matcher(input);
      if (matcher.matches()) {
        return create(matcher.group(1), HTTPS_PORT, matcher.group(2));
      }
    }
    throw invalidRepository();
  }

  private static SkillSourceAddress create(String rawHost, int port, String rawPath) {
    String host = rawHost.toLowerCase(Locale.ROOT);
    if (!DNS_NAME.matcher(host).matches()
        || host.endsWith(".localhost")
        || port < 1
        || port > 65535) {
      throw invalidRepository();
    }
    String path = rawPath.endsWith("/") ? rawPath.substring(0, rawPath.length() - 1) : rawPath;
    String[] segments = path.split("/", -1);
    for (String segment : segments) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw invalidRepository();
      }
    }
    if (host.equals("github.com")) {
      String name = segments[segments.length - 1];
      name = name.endsWith(".git") ? name.substring(0, name.length() - 4) : name;
      if (segments.length != 2 || name.isEmpty() || name.equals(".") || name.equals("..")) {
        throw invalidRepository();
      }
      path = segments[0] + "/" + name + ".git";
    }
    String authority = port == HTTPS_PORT ? host : host + ":" + port;
    return new SkillSourceAddress(host, port, "https://" + authority + "/" + path);
  }

  /** 只接受分支短名；完整 ref、提交 ID 与通配写法都不是分支名。 */
  static String requireBranch(String branch) {
    boolean invalid =
        SkillSourceText.utf8Length(branch) > MAX_BRANCH_BYTES
            || branch.equals("@")
            || branch.startsWith("-")
            || branch.startsWith("refs/")
            || branch.contains("..")
            || branch.contains("@{")
            || COMMIT.matcher(branch).matches()
            || branch
                .codePoints()
                .anyMatch(
                    c ->
                        Character.isISOControl(c)
                            || SkillSourceText.isWhitespace(c)
                            || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE
                            || "~^:?*[\\".indexOf(c) >= 0);
    for (String component : branch.split("/", -1)) {
      invalid |=
          component.isEmpty()
              || component.startsWith(".")
              || component.endsWith(".")
              || component.endsWith(".lock");
    }
    if (invalid) {
      throw DomainException.validationReason(
          "SKILL_BRANCH_INVALID", "branch must be a plain Git branch name such as main");
    }
    return branch;
  }

  private static DomainException invalidRepository() {
    return DomainException.validationReason(
        "SKILL_REPOSITORY_INVALID",
        "repository must be GitHub owner/repo, an HTTPS Git URL without credentials, or a"
            + " git@host:owner/repo.git address");
  }
}
