package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryArgs.Action;

import java.util.List;

class ExecutionDiscoveryArgsTest {
  @Test
  void acceptsOnlySubjectThenUniqueKeyValuePairs() {
    Long from = 9007199254740993L;
    var args =
        ExecutionDiscoveryArgs.parse(
            Action.FIND,
            List.of("123/%", "--limit", "100", "--from", from.toString(), "--in", "topics"));
    assertEquals(new ExecutionDiscoveryArgs("123/%", "topics", from, 100), args);
    assertEquals(20, ExecutionDiscoveryArgs.parse(Action.LIST, List.of("topics")).limit());
    for (var bad :
        List.of(
            List.of("--limit", "1"),
            List.of("topics", "--limit", "0"),
            List.of("topics", "--limit", "101"),
            List.of("topics", "--limit", "1", "--limit", "2"),
            List.of("topics", "--from", "0-0-0-0-1"),
            List.of("topics", "--limit"),
            List.of("topics", "--in", "agents"),
            List.of("topics", "--cursor", from.toString()))) {
      assertThrows(
          IllegalArgumentException.class, () -> ExecutionDiscoveryArgs.parse(Action.LIST, bad));
    }
    for (String invalid : List.of("agents", "0", "01", "-1", "+1", "9223372036854775808")) {
      assertThrows(IllegalArgumentException.class, () -> ExecutionDiscoveryArgs.id(invalid));
    }
  }
}
