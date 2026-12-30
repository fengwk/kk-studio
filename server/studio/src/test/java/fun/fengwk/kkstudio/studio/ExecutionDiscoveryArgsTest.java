package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;

class ExecutionDiscoveryArgsTest {
  @Test
  void treeOnlyAcceptsOptionalFolderAndUniqueBoundedOptions() {
    Long from = 9007199254740993L;
    assertEquals(
        new ExecutionDiscoveryArgs(12L, 23L, from, 100),
        ExecutionDiscoveryArgs.parse(
            "space.list",
            List.of("12", "--limit", "100", "--from", from.toString(), "--space", "23")));
    assertEquals(
        new ExecutionDiscoveryArgs(null, null, null, 20),
        ExecutionDiscoveryArgs.parse("space.list", List.of()));
    for (var bad :
        List.of(
            List.of("topics"),
            List.of("0"),
            List.of("01"),
            List.of("+1"),
            List.of("9223372036854775808"),
            List.of("--space", "0"),
            List.of("--limit", "0"),
            List.of("--limit", "101"),
            List.of("--limit", "1", "--limit", "2"),
            List.of("--from"),
            List.of("--in", "agents"))) {
      assertThrows(
          IllegalArgumentException.class, () -> ExecutionDiscoveryArgs.parse("space.list", bad));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> ExecutionDiscoveryArgs.parse("folder.show", List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> ExecutionDiscoveryArgs.parse("environment.show", List.of("2", "--space", "3")));
  }
}
