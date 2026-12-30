package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.List;
import java.util.Set;

record ExecutionDiscoveryArgs(
    @Nullable Long id, @Nullable Long space, @Nullable Long from, int limit) {
  static ExecutionDiscoveryArgs parse(String name, List<String> args) {
    boolean subject = !args.isEmpty() && !args.getFirst().startsWith("--");
    switch (name) {
      case "space.list", "space.show", "thread.list" -> {}
      case "folder.show", "session.show", "environment.show" -> {
        if (!subject) {
          throw new IllegalArgumentException();
        }
      }
      default -> {
        if (subject) {
          throw new IllegalArgumentException();
        }
      }
    }
    Set<String> optional =
        switch (name) {
          case "space.list" -> Set.of("--space", "--from", "--limit");
          case "folder.show", "session.show", "space.member.list" -> Set.of("--space");
          default -> Set.of();
        };
    var flags =
        DelegationFlags.parse(subject ? args.subList(1, args.size()) : args, Set.of(), optional);
    long limit = DecimalLongs.parsePositive(flags.getOrDefault("--limit", "20"), "limit");
    if (limit > 100) {
      throw new IllegalArgumentException();
    }
    return new ExecutionDiscoveryArgs(
        subject ? DecimalLongs.parsePositive(args.getFirst(), "id") : null,
        DelegationFlags.optionalId(flags, "--space"),
        DelegationFlags.optionalId(flags, "--from"),
        (int) limit);
  }
}
