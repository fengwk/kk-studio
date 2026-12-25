package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

/** 用例与 Daemon 的 internal/skillset 判定保持一致。 */
class SkillSourceMetadataTest {

  @Test
  void parsesFrontMatterLikeTheDaemon() {
    assertEquals(
        new SkillSourceMetadata("Git Helper", "Helps with git"),
        parse(
            "\ufeff--- \r\nname: 'Git Helper'\r\ndescription: >-\r\n  Helps\r\n  with git\r\n"
                + "metadata: {a: [1, 2]}\r\n---\r\n# body\r\n"));
    // YAML 1.1 会把这些值解析成布尔与六十进制整数。
    assertEquals(
        new SkillSourceMetadata("on", "1:30"), parse("---\nname: on\ndescription: 1:30\n---"));
    assertEquals("x", parse("---\nname: \"\\u00a0x \"\ndescription: d\n---\n").name());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "name: one\n",
        "---\nname: one\ndescription: d\n",
        "---\n---\n",
        "---\n- name\n---\n",
        "---\nname: one\ndescription: [secret-text\n---\n",
        "---\nname: one\ndescription: a\n...\n--- # second\nname: two\ndescription: b\n---\n",
        "---\nname: 1\ndescription: d\n---\n",
        "---\nname: true\ndescription: d\n---\n",
        "---\nname: 2024-01-01\ndescription: d\n---\n",
        "---\nname: one\ndescription: '  '\n---\n",
        "---\nname: one\nname: two\ndescription: d\n---\n",
        "---\nx: &a one\nname: *a\ndescription: d\n---\n",
        "---\nname: \"one\\nbreak\"\ndescription: d\n---\n",
        "---\nname: !custom one\ndescription: d\n---\n",
      })
  void rejectsMetadataTheDaemonWouldIgnore(String content) {
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> parse(content));
    assertFalse(error.getMessage().contains("secret-text"));
  }

  @Test
  void rejectsNulInNameAndReplacesNulInDescription() {
    IllegalArgumentException nameError =
        assertThrows(
            IllegalArgumentException.class,
            () -> parse("---\nname: \"a\\0b\"\ndescription: d\n---\n"));
    assertTrue(nameError.getMessage().contains("control characters"));

    SkillSourceMetadata metadata = parse("---\nname: one\ndescription: \"a\\0b\"\n---\n");
    assertEquals("a\uFFFDb", metadata.description());
  }

  @Test
  void rejectsOverlongNameAndInvalidUtf8() {
    assertThrows(
        IllegalArgumentException.class,
        () -> parse("---\nname: " + "a".repeat(129) + "\ndescription: d\n---\n"));
    assertThrows(
        IllegalArgumentException.class,
        () -> SkillSourceMetadata.parse(new byte[] {(byte) 0xff, (byte) 0xfe}));
  }

  private static SkillSourceMetadata parse(String content) {
    return SkillSourceMetadata.parse(content.getBytes(StandardCharsets.UTF_8));
  }
}
