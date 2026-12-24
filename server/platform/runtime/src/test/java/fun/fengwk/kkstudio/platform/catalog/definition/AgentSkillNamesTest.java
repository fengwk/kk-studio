package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/** Skill names are exact, bounded text without control characters. */
class AgentSkillNamesTest {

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
      assertEquals(name, AgentSkillNames.require(name));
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
      assertThrows(IllegalArgumentException.class, () -> AgentSkillNames.require(name));
    }
  }

  @Test
  void listsAreBoundedAndFreeOfNullsAndDuplicates() {
    List<String> boundary = IntStream.range(0, 128).mapToObj(index -> "skill-" + index).toList();
    assertDoesNotThrow(() -> AgentSkillNames.validateAll(boundary));

    List<String> tooMany = IntStream.range(0, 129).mapToObj(index -> "skill-" + index).toList();
    assertTrue(rejection(tooMany).contains("at most 128"));
    assertTrue(rejection(List.of("review", "review")).contains("duplicates: review"));
    assertTrue(rejection(Arrays.asList("dev", null)).contains("canonical names"));
    assertTrue(rejection(null).contains("required"));
  }

  private static String rejection(List<String> names) {
    return assertThrows(IllegalArgumentException.class, () -> AgentSkillNames.validateAll(names))
        .getMessage();
  }
}
