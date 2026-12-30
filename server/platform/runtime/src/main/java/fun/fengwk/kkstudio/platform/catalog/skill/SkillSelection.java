package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageStore.Stored;

import java.util.List;

/** 对名称整串匹配；* 任意长度，? 一个 Unicode 码点，其他字符为字面量。 */
record SkillSelection(List<String> patterns) {
  SkillSelection {
    if (patterns.size() > 128) {
      throw DomainException.validation("includePatterns", "at most 128 patterns");
    }
    for (String pattern : patterns) {
      try {
        AgentSkillNames.require(pattern);
      } catch (IllegalArgumentException e) {
        throw DomainException.validation("includePatterns", e.getMessage());
      }
    }
    patterns = patterns.stream().distinct().toList();
  }

  static SkillSelection of(@Nullable List<String> requested, @Nullable Stored current) {
    if (requested == null && current != null) {
      return new SkillSelection(current.dto().includePatterns());
    }
    return new SkillSelection(requested == null || requested.isEmpty() ? List.of("*") : requested);
  }

  boolean includes(String name) {
    int[] text = name.codePoints().toArray();
    return patterns.stream().anyMatch(pattern -> matches(pattern.codePoints().toArray(), text));
  }

  private static boolean matches(int[] glob, int[] text) {
    int i = 0, j = 0, star = -1, retry = 0;
    while (i < text.length) {
      if (j < glob.length && glob[j] == '*') {
        star = j++;
        retry = i;
      } else if (j < glob.length && (glob[j] == '?' || glob[j] == text[i])) {
        i++;
        j++;
      } else if (star >= 0) {
        j = star + 1;
        i = ++retry;
      } else {
        return false;
      }
    }
    while (j < glob.length && glob[j] == '*') {
      j++;
    }
    return j == glob.length;
  }
}
