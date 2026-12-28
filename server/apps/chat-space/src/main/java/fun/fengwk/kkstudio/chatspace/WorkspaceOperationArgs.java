package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.id.Uuids;

import java.util.List;
import java.util.UUID;

/**
 * Strict --flag value string pairs for workspace CLI operations; unknown or duplicate flags fail.
 */
final class WorkspaceOperationArgs {
  private WorkspaceOperationArgs() {}

  record Checkpoint(UUID thread, UUID entry) {}

  record Diff(UUID thread, UUID from, UUID to) {}

  static @Nullable UUID inspect(List<String> args) {
    if (args.size() != 2 || !"--thread".equals(args.get(0))) {
      return null;
    }
    return Uuids.parseCanonicalOrNull(args.get(1));
  }

  static @Nullable Checkpoint checkpoint(List<String> args) {
    UUID thread = null;
    UUID entry = null;
    if (args.size() != 4) {
      return null;
    }
    for (int i = 0; i < args.size(); i += 2) {
      UUID value = Uuids.parseCanonicalOrNull(args.get(i + 1));
      if (value == null) {
        return null;
      }
      if ("--thread".equals(args.get(i)) && thread == null) {
        thread = value;
      } else if ("--entry".equals(args.get(i)) && entry == null) {
        entry = value;
      } else {
        return null;
      }
    }
    return thread == null || entry == null ? null : new Checkpoint(thread, entry);
  }

  static @Nullable Diff diff(List<String> args) {
    UUID thread = null;
    UUID from = null;
    UUID to = null;
    if (args.size() != 6) {
      return null;
    }
    for (int i = 0; i < args.size(); i += 2) {
      UUID value = Uuids.parseCanonicalOrNull(args.get(i + 1));
      if (value == null) {
        return null;
      }
      if ("--thread".equals(args.get(i)) && thread == null) {
        thread = value;
      } else if ("--from".equals(args.get(i)) && from == null) {
        from = value;
      } else if ("--to".equals(args.get(i)) && to == null) {
        to = value;
      } else {
        return null;
      }
    }
    if (thread == null || from == null || to == null) {
      return null;
    }
    return new Diff(thread, from, to);
  }
}
