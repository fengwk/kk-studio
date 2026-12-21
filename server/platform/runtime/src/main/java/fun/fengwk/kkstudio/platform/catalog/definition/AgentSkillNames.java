package fun.fengwk.kkstudio.platform.catalog.definition;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Canonical name shape for Agent skill selections; this does not check whether a host skill exists.
 *
 * <p>Names are compared and persisted exactly after surrounding whitespace is trimmed. Internal
 * spaces, punctuation, case, and Unicode are preserved.
 */
public final class AgentSkillNames {

  public static final int MAX_CODE_POINTS = 128;
  public static final int MAX_NAMES = 128;

  private AgentSkillNames() {}

  public static String require(String value) {
    if (value == null) {
      throw new IllegalArgumentException("skill name is required");
    }
    if (!value.equals(value.strip())) {
      throw new IllegalArgumentException("skill name must not have surrounding whitespace");
    }
    int codePoints = value.codePointCount(0, value.length());
    if (codePoints < 1 || codePoints > MAX_CODE_POINTS) {
      throw new IllegalArgumentException(
          "skill name must be 1-" + MAX_CODE_POINTS + " Unicode code points");
    }
    value
        .codePoints()
        .forEach(
            codePoint -> {
              if (isForbidden(codePoint)) {
                throw new IllegalArgumentException(
                    "skill name must not contain control characters or line breaks");
              }
            });
    return value;
  }

  /** Validates a canonical, ordered, duplicate-free skill name list. */
  public static void validateAll(List<String> skills) {
    if (skills == null) {
      throw new IllegalArgumentException("agent config skills is required");
    }
    if (skills.size() > MAX_NAMES) {
      throw new IllegalArgumentException(
          "agent config skills must contain at most " + MAX_NAMES + " names");
    }
    Set<String> seen = new HashSet<>();
    for (String skill : skills) {
      try {
        require(skill);
      } catch (IllegalArgumentException error) {
        throw new IllegalArgumentException(
            "agent config skills must contain canonical names: " + skill, error);
      }
      if (!seen.add(skill)) {
        throw new IllegalArgumentException(
            "agent config skills must not contain duplicates: " + skill);
      }
    }
  }

  private static boolean isForbidden(int codePoint) {
    if (Character.isISOControl(codePoint)) {
      return true;
    }
    int type = Character.getType(codePoint);
    return type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
  }
}
