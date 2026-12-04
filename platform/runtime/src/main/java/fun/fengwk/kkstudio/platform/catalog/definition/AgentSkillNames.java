package fun.fengwk.kkstudio.platform.catalog.definition;

import java.util.regex.Pattern;

/**
 * Canonical name shape for Agent skill selections; this does not check whether a host skill exists.
 */
public final class AgentSkillNames {

  private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");

  private AgentSkillNames() {}

  public static String require(String value) {
    if (value == null || value.length() > 64 || !NAME.matcher(value).matches()) {
      throw new IllegalArgumentException(
          "skill name must be 1-64 lowercase letters or digits separated by single hyphens");
    }
    return value;
  }
}
