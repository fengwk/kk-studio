package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.id.Uuids;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;

record ExecutionDiscoveryArgs(
    @Nullable String subject, @Nullable String in, @Nullable UUID from, int limit) {
  enum Action {
    SHOW,
    LIST,
    INFO,
    FIND,
    INSPECT
  }

  static ExecutionDiscoveryArgs parse(Action action, List<String> args) {
    String subject = args.size() % 2 == 0 ? null : args.getFirst();
    if (subject != null && (subject.isBlank() || subject.indexOf('\0') >= 0)) {
      throw new IllegalArgumentException();
    }
    var options = new HashMap<String, String>();
    int start = subject == null ? 0 : 1;
    for (int i = start; i < args.size(); i += 2) {
      String key = args.get(i);
      String value = args.get(i + 1);
      boolean allowed =
          switch (key) {
            case "--in" -> action == Action.FIND;
            case "--from", "--limit" -> action == Action.FIND
                || (action == Action.LIST && subject != null);
            default -> false;
          };
      if (!allowed || value.isBlank() || options.putIfAbsent(key, value) != null) {
        throw new IllegalArgumentException();
      }
    }
    String rawLimit = options.getOrDefault("--limit", "20");
    if (!rawLimit.matches("[1-9][0-9]{0,2}") || Integer.parseInt(rawLimit) > 100) {
      throw new IllegalArgumentException();
    }
    String from = options.get("--from");
    return new ExecutionDiscoveryArgs(
        subject, options.get("--in"), from == null ? null : id(from), Integer.parseInt(rawLimit));
  }

  static UUID id(@Nullable String value) {
    UUID id = value == null ? null : Uuids.parseCanonicalOrNull(value);
    if (id == null) {
      throw new IllegalArgumentException();
    }
    return id;
  }
}
