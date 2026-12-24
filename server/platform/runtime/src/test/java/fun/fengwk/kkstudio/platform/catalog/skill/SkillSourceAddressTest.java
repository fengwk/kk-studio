package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainException;

class SkillSourceAddressTest {

  @ParameterizedTest
  @CsvSource({
    "owner/repo, https://github.com/owner/repo.git",
    "owner/repo.git, https://github.com/owner/repo.git",
    "https://GitHub.com:443/owner/repo/, https://github.com/owner/repo.git",
    "git@github.com:owner/repo.git, https://github.com/owner/repo.git",
    "ssh://git@github.com/owner/repo.git, https://github.com/owner/repo.git",
    "git@git.example.com:group/sub/repo.git, https://git.example.com/group/sub/repo.git",
    "https://git.example.com:8443/repo, https://git.example.com:8443/repo",
  })
  void normalizesSupportedAddressesToHttps(String input, String expected) {
    assertEquals(expected, SkillSourceAddress.parse(input).url());
  }

  // 数字或十六进制主机会被 curl 当成 IP 地址，绕过按主机名固定的 DNS 结果。
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " owner/repo",
        "owner",
        "owner/..",
        "owner/.git",
        "--upload-pack=x/repo\n",
        "http://git.example.com/owner/repo",
        "file:///tmp/repo",
        "ext::sh -c id",
        "/tmp/repo",
        "https://user:secret@git.example.com/owner/repo",
        "https://git.example.com/owner/repo?x=1",
        "https://git.example.com/owner/repo#x",
        "https://git.example.com/owner/%2e%2e/repo",
        "https://git.example.com/owner//repo",
        "https://git.example.com/../repo",
        "https://git.example.com:0/repo",
        "https://git.example.com:65536/repo",
        "https://git.example.com./repo",
        "https://127.0.0.1/repo",
        "https://0177.0.0.1/repo",
        "https://2130706433/repo",
        "https://127.0.0.0x1/repo",
        "https://[::1]/repo",
        "https://localhost/repo",
        "https://a.localhost/repo",
        "https://github.com/owner/repo/tree/main",
        "root@github.com:owner/repo.git",
        "ssh://git@github.com:22/owner/repo.git",
      })
  void rejectsAddressesThatCannotBePinned(String input) {
    DomainException error =
        assertThrows(DomainException.class, () -> SkillSourceAddress.parse(input));
    assertEquals("SKILL_REPOSITORY_INVALID", error.reason());
    assertFalse(error.getMessage().contains("secret"));
  }

  @Test
  void rejectsOversizedAddressWithoutExhaustingTheMatcher() {
    assertThrows(DomainException.class, () -> SkillSourceAddress.parse("a/".repeat(100_000)));
    assertThrows(
        DomainException.class,
        () -> SkillSourceAddress.parse("https://git.example.com/" + "a/".repeat(1000) + "!"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"main", "feature/技能", "release-1.0", "user@fix"})
  void acceptsPlainBranchNames(String branch) {
    assertEquals(branch, SkillSourceAddress.requireBranch(branch));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "-x",
        "refs/heads/main",
        "refs/tags/v1",
        "a..b",
        "a b",
        "a:b",
        "a*",
        "a?",
        "a[b",
        "a\\b",
        "a~1",
        "a^",
        "@",
        "a@{1}",
        "a//b",
        "/a",
        "a/",
        ".a",
        "a/.b",
        "a.",
        "a.lock",
        "a\nb",
        "0123456789012345678901234567890123456789"
      })
  void rejectsAnythingThatIsNotAPlainBranchName(String branch) {
    assertThrows(DomainException.class, () -> SkillSourceAddress.requireBranch(branch));
  }
}
