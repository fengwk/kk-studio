package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.SourceFile;

import java.util.List;

class SkillPackageArchiveTest {
  @Test
  void defaultsToAllAndMatchesWholeNamesNotPathsOrRegex() {
    assertThat(SkillSelection.of(null, null).includes("任意名称")).isTrue();
    assertThat(SkillSelection.of(List.of(), null).includes("任意名称")).isTrue();
    var selection = new SkillSelection(List.of("a.b", "*foo?", "重构"));
    assertThat(selection.includes("a.b")).isTrue();
    assertThat(selection.includes("axb")).isFalse();
    assertThat(selection.includes("prefixfoo🧰")).isTrue();
    assertThat(selection.includes("prefixfoo")).isFalse();
    assertThat(selection.includes("重构")).isTrue();
    assertThat(selection.includes("dir/重构")).isFalse();
  }

  @Test
  void aggregateBudgetIncludesManifest() {
    var files =
        List.of(
            new SourceFile("SKILL.md", false, new byte[1]),
            new SourceFile("asset", false, new byte[(16 << 20) - 1]));
    var skills =
        List.of(new Candidate("a", "a", "about", files), new Candidate("b", "b", "about", files));
    assertThatThrownBy(() -> SkillPackageArchive.build("tools", "", skills))
        .isInstanceOf(DomainException.class);
  }
}
