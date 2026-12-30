package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscovery.Browse;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscovery.Inspect;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscovery.Request;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscovery.Summary;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Scope;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Target;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.HashMap;
import java.util.List;

record ExecutionDiscoveryArgs(
    @Nullable String subject, @Nullable String in, @Nullable Long from, int limit) {
  enum Action {
    SHOW,
    LIST,
    INFO,
    FIND,
    INSPECT
  }

  static Request request(Action action, boolean personal, List<String> raw) {
    var args = parse(action, raw);
    return switch (action) {
      case SHOW, INFO -> {
        if (action == Action.INFO && !personal) {
          yield new Inspect(id(args.subject));
        }
        if (!raw.isEmpty()) {
          throw new IllegalArgumentException();
        }
        yield action == Action.SHOW ? Summary.SPACE : Summary.ACCOUNT;
      }
      case INSPECT -> new Inspect(id(args.subject));
      case LIST -> args.subject == null
          ? Summary.COLLECTIONS
          : new Browse(target(personal, args.subject), null, args.from, args.limit);
      case FIND -> {
        if (args.subject == null) {
          throw new IllegalArgumentException();
        }
        yield new Browse(target(personal, args.in), args.subject, args.from, args.limit);
      }
    };
  }

  private static Target target(boolean personal, @Nullable String value) {
    return switch (value) {
      case null -> new Target(personal ? Scope.ASSETS : Scope.ALL, null);
      case "agents" -> new Target(Scope.AGENTS, null);
      case "environments" -> new Target(Scope.ENVIRONMENTS, null);
      default -> {
        if (personal) {
          throw new IllegalArgumentException();
        }
        yield "topics".equals(value)
            ? new Target(Scope.TOPICS, null)
            : new Target(Scope.CONTAINERS, id(value));
      }
    };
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

  static Long id(@Nullable String value) {
    if (value == null) {
      throw new IllegalArgumentException();
    }
    return DecimalLongs.parsePositive(value, "id");
  }
}
