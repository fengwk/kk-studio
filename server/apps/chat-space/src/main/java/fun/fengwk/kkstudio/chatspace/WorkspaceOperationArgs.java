package fun.fengwk.kkstudio.chatspace;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class WorkspaceOperationArgs {
  private WorkspaceOperationArgs() {}

  record Checkpoint(Long thread, Long entry) {}

  record Diff(Long thread, Long from, Long to) {}

  record Rebuild(Long thread, UUID confirmation) {}

  record Merge(Long target, UUID key, ChatSpaceMergeCreateDTO request) {}

  private static Long id(String value) {
    try {
      return DecimalLongs.parsePositive(value, "id");
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  static Long inspect(List<String> args, Long root) {
    return switch (args.size()) {
      case 0 -> root;
      case 1 -> id(args.getFirst());
      default -> null;
    };
  }

  static Checkpoint checkpoint(List<String> args, Long root) {
    int offset = args.size() - 2;
    if (offset < 0 || offset > 1 || !"--entry".equals(args.get(offset))) {
      return null;
    }
    Long thread = inspect(args.subList(0, offset), root);
    Long entry = id(args.getLast());
    return thread == null || entry == null ? null : new Checkpoint(thread, entry);
  }

  static Diff diff(List<String> args, Long root) {
    int offset = args.size() - 4;
    if (offset < 0 || offset > 1) {
      return null;
    }
    Long thread = inspect(args.subList(0, offset), root);
    var flags = pairs(args.subList(offset, args.size()));
    Long from = id(flags.get("--from"));
    Long to = id(flags.get("--to"));
    return thread == null || from == null || to == null ? null : new Diff(thread, from, to);
  }

  static Rebuild rebuild(List<String> args) {
    if (args.size() != 1 && args.size() != 3) {
      return null;
    }
    Long thread = id(args.getFirst());
    if (thread == null) {
      return null;
    }
    if (args.size() == 1) {
      return new Rebuild(thread, null);
    }
    UUID token = Uuids.parseCanonicalOrNull(args.getLast());
    return token != null && "--confirmation".equals(args.get(1))
        ? new Rebuild(thread, token)
        : null;
  }

  static Merge merge(List<String> args) {
    if (args.size() != 12) {
      return null;
    }
    var flags = pairs(args);
    if (!flags
        .keySet()
        .equals(Set.of("--from", "--to", "--from-head", "--to-head", "--message", "--key"))) {
      return null;
    }
    Long from = id(flags.get("--from"));
    Long to = id(flags.get("--to"));
    Long sourceHead = id(flags.get("--from-head"));
    Long targetHead = id(flags.get("--to-head"));
    UUID key = Uuids.parseCanonicalOrNull(flags.get("--key"));
    String message = flags.get("--message");
    if (from == null
        || to == null
        || from.equals(to)
        || sourceHead == null
        || targetHead == null
        || key == null
        || message.isBlank()) {
      return null;
    }
    return new Merge(to, key, new ChatSpaceMergeCreateDTO(from, sourceHead, targetHead, message));
  }

  private static Map<String, String> pairs(List<String> args) {
    Map<String, String> flags = new HashMap<>();
    for (int i = 0; i < args.size(); i += 2) {
      flags.put(args.get(i), args.get(i + 1));
    }
    return flags;
  }
}
