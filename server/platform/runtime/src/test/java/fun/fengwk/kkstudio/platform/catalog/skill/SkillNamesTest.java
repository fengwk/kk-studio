package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

/** Skill names are exact, bounded text without control characters. */
class SkillNamesTest {

  @Test
  void acceptsExactUnicodeNamesUpTo128CodePoints() {
    for (String name :
        List.of(
            "Git Helper",
            "Review_Skill",
            "my/skill",
            "my:skill",
            "my@skill",
            "my\\skill",
            "制图",
            "\uD83D\uDE00".repeat(128))) {
      assertEquals(name, SkillNames.require(name));
    }
  }

  @Test
  void rejectsNonCanonicalNames() {
    for (String name :
        Arrays.asList(
            null,
            "",
            " ",
            " dev ",
            "line\nbreak",
            "tab\tname",
            "cr\rname",
            "my\u2028skill",
            "a".repeat(129))) {
      assertThrows(IllegalArgumentException.class, () -> SkillNames.require(name));
    }
  }

  @Test
  void selectionValidatesPatternsBeforeDeduplicating() {
    var patterns = IntStream.range(0, 128).mapToObj(index -> "skill-" + index).toList();
    assertEquals(patterns, new SkillSelection(patterns).patterns());
    assertEquals(List.of("review"), new SkillSelection(List.of("review", "review")).patterns());
    assertThrows(
        DomainException.class, () -> new SkillSelection(Collections.nCopies(129, "review")));
    assertThrows(DomainException.class, () -> new SkillSelection(Arrays.asList("dev", null)));
  }
}
