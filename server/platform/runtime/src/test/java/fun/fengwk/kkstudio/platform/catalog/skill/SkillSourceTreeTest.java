package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/** 恶意树对象无法用正常 Git 命令构造，因此直接输入 ls-tree 记录。 */
class SkillSourceTreeTest {

  private static final String OBJECT = "0123456789012345678901234567890123456789";

  @Test
  void outermostSkillFileOwnsNestedOnes() throws IOException {
    SkillSourceTree tree =
        read(
            file("README.md", 1),
            directory("skills"),
            directory("skills/a"),
            file("skills/a/SKILL.md", 1),
            directory("skills/a/sub"),
            file("skills/a/sub/SKILL.md", 1),
            directory("skills/b"),
            file("skills/b/notes.md", 1));
    assertEquals(Set.of("skills/a"), tree.skills().keySet());
    assertEquals(
        List.of("SKILL.md", "sub/SKILL.md"),
        tree.skills().get("skills/a").stream().map(SkillSourceTree.Item::path).toList());

    SkillSourceTree root = read(file("SKILL.md", 1), directory("a"), file("a/SKILL.md", 1));
    assertEquals(Set.of("."), root.skills().keySet());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "../x",
        "/x",
        "a/../x",
        "a//x",
        ".git/config",
        "a/.GIT/x",
        "a\\x",
        "a:x",
        "a\nx",
        "NUL",
        "com1.txt",
        "x.",
        "x ",
        "a/SKILL.md/"
      })
  void rejectsUnsafePaths(String path) {
    assertReason("SKILL_SOURCE_UNSAFE", file(path, 1));
  }

  @Test
  void rejectsSpecialEntriesAndNonUtf8Paths() {
    assertReason("SKILL_SOURCE_UNSAFE", "120000 blob " + OBJECT + "       4\tlink");
    assertReason("SKILL_SOURCE_UNSAFE", "160000 commit " + OBJECT + "       -\tmodule");
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                SkillSourceTree.read(
                    new ByteArrayInputStream(
                        (file("\u00ff", 1) + "\0").getBytes(StandardCharsets.ISO_8859_1))));
    assertEquals("SKILL_SOURCE_UNSAFE", error.reason());
  }

  @Test
  void rejectsPathsThatCollideOnOtherFileSystems() {
    assertReason("SKILL_SOURCE_UNSAFE", file("a", 1), file("a", 1));
    assertReason("SKILL_SOURCE_UNSAFE", directory("Docs"), directory("docs"));
    assertReason("SKILL_SOURCE_UNSAFE", file("\u00e9", 1), file("e\u0301", 1));
    assertReason("SKILL_SOURCE_UNSAFE", file("stra\u00dfe", 1), file("STRASSE", 1));
  }

  @Test
  void rejectsReservedMetadataNameOnlyAtSkillRoot() throws IOException {
    assertReason("SKILL_SOURCE_UNSAFE", file("a/SKILL.md", 1), file("a/.KK-Studio-Skill.json", 1));
    assertReason(
        "SKILL_SOURCE_UNSAFE", file("a/SKILL.md", 1), file("a/.kk-studio-skill.json/x", 1));
    assertEquals(
        2,
        read(file("a/SKILL.md", 1), file("a/b/.kk-studio-skill.json", 1)).skills().get("a").size());
  }

  @Test
  void enforcesSizeCountAndDepthLimits() throws IOException {
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", file("SKILL.md", (64 << 10) + 1));
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", file("SKILL.md", 1), file("a", 16 << 20));
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", file("a", 128 << 20), file("b", 1));
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", file("a".repeat(200) + "/" + "b/".repeat(500), 1));
    assertEquals(1, read(file("d/".repeat(12) + "SKILL.md", 1)).skills().size());
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", file("d/".repeat(13) + "x", 1));
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", directory("d/".repeat(12) + "d"));

    assertEquals(512, read(files("s/f", 511, "s/SKILL.md")).skills().get("s").size());
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", files("s/f", 512, "s/SKILL.md"));
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", files("f", 4096, "g"));

    String[] skills = new String[129];
    for (int index = 0; index < skills.length; index++) {
      skills[index] = file("s" + index + "/SKILL.md", 1);
    }
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", skills);

    // 只含空目录的树不受文件数约束，仍须有界。
    String[] directories = new String[SkillSourceTree.MAX_ENTRIES + 1];
    for (int index = 0; index < directories.length; index++) {
      directories[index] = directory("d" + index);
    }
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", directories);
  }

  private static String[] files(String prefix, int count, String last) {
    String[] records = new String[count + 1];
    for (int index = 0; index < count; index++) {
      records[index] = file(prefix + index, 1);
    }
    records[count] = file(last, 1);
    return records;
  }

  private static String file(String path, long size) {
    return "100644 blob " + OBJECT + " " + String.format("%7d", size) + "\t" + path;
  }

  private static String directory(String path) {
    return "040000 tree " + OBJECT + "       -\t" + path;
  }

  private static void assertReason(String reason, String... records) {
    assertEquals(reason, assertThrows(DomainException.class, () -> read(records)).reason());
  }

  private static SkillSourceTree read(String... records) throws IOException {
    String output = String.join("\0", records) + "\0";
    return SkillSourceTree.read(new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)));
  }
}
