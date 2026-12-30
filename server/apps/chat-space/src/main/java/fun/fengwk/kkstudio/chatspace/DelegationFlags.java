package fun.fengwk.kkstudio.chatspace;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Strict {@code --flag value} pair parser; no positional, repeated or {@code --flag=value} forms.
 */
final class DelegationFlags {
  private DelegationFlags() {}

  static Map<String, String> parse(List<String> args, Set<String> required, Set<String> optional) {
    if (args == null || args.size() % 2 != 0) {
      throw new IllegalArgumentException("Expected --flag value pairs");
    }
    Map<String, String> values = new LinkedHashMap<>();
    for (int i = 0; i < args.size(); i += 2) {
      String flag = args.get(i);
      if ((!required.contains(flag) && !optional.contains(flag))
          || values.putIfAbsent(flag, args.get(i + 1)) != null) {
        throw new IllegalArgumentException("Unexpected or repeated flag: " + flag);
      }
    }
    if (!values.keySet().containsAll(required)) {
      throw new IllegalArgumentException("Missing required flag");
    }
    return values;
  }

  static UUID uuid(Map<String, String> flags, String name) {
    UUID parsed = Uuids.parseCanonicalOrNull(flags.get(name));
    if (parsed == null) {
      throw new IllegalArgumentException(name + " must be a canonical UUID");
    }
    return parsed;
  }

  static Long thread(List<String> args) {
    if (args == null || args.isEmpty()) {
      throw new IllegalArgumentException("Expected thread");
    }
    return DecimalLongs.parsePositive(args.getFirst(), "thread");
  }

  static Long id(Map<String, String> flags, String name) {
    return DecimalLongs.parsePositive(flags.get(name), name);
  }

  static Long optionalId(Map<String, String> flags, String name) {
    return flags.containsKey(name) ? id(flags, name) : null;
  }

  static Long parent(Map<String, String> flags) {
    return "root".equals(flags.get("--parent")) ? null : optionalId(flags, "--parent");
  }

  static String text(Map<String, String> flags, String name) {
    String value = flags.get(name);
    if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException(name + " must be non-blank text");
    }
    return value;
  }

  static long timeoutSeconds(Map<String, String> flags, String name) {
    String raw = flags.get(name);
    if (raw == null || !raw.matches("0|[1-9]|1[0-5]")) {
      throw new IllegalArgumentException(name + " must be an integer from 0 to 15");
    }
    return Long.parseLong(raw);
  }
}
