package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonObject;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The fixed execution-call vocabulary. Authorization and effects stay with the handlers. */
public final class ExecutionCallOperations {
  // Mirrors studio_operations.go. Write keys are supplied by the CLI and required on the wire.
  private static final Map<String, Syntax> STUDIO =
      Map.ofEntries(
          studio("space.show", "", ""),
          studio("space.list", "SPACE_TARGET?", "from:ID? limit:LIMIT?"),
          studio("space.info", "ID", ""),
          studio("space.find", "NAME", "in:SPACE_TARGET? from:ID? limit:LIMIT?"),
          studio("user.info", "", ""),
          studio("user.list", "USER_TARGET?", "from:ID? limit:LIMIT?"),
          studio("user.inspect", "ID", ""),
          studio("user.find", "NAME", "in:USER_TARGET? from:ID? limit:LIMIT?"),
          studio("group.create", "", "name:NAME parent:PARENT?"),
          studio("group.rename", "ID", "name:NAME expect-name:NAME"),
          studio("group.move", "ID", "to:PARENT expect-parent:PARENT before:ID? after:ID?"),
          studio("group.remove", "ID", ""),
          studio(
              "session.create",
              "",
              "title:TEXT agent:ID environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID"),
          studio("session.rename", "ID", "title:TEXT expect-title:TEXT"),
          studio("session.move", "ID", "to:PARENT expect-parent:PARENT before:ID? after:ID?"),
          studio("session.remove", "ID", ""),
          studio(
              "session.fork",
              "ID",
              "at:ID title:TEXT environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID"),
          studio("session.export", "ID?", ""),
          studio("trash.list", "", "from:ID? limit:LIMIT?"),
          studio("trash.restore", "ID", "to:PARENT"),
          studio("trash.delete", "ID", "confirmation:TOKEN?"),
          studio("thread.status", "ID?", ""),
          studio("thread.history", "ID?", "from:ID? around:ID? limit:LIMIT? detail:SWITCH?"),
          studio("thread.search", "QUERY", "in:THREAD_SCOPE? from:ID? limit:LIMIT?"),
          studio("thread.settings", "ID?", ""),
          studio("thread.jobs", "ID?", ""),
          studio("thread.interactions", "ID?", "cursor:CURSOR?"),
          studio(
              "thread.send",
              "ID",
              "message:MESSAGE control:ID? head:ID? agent:ID? model:TEXT? attachments:IDS? key:UUID"),
          studio("thread.wait", "ID", "key:UUID timeout:SECONDS?"),
          studio("thread.branch", "ID", "at:ID name:NAME message:MESSAGE key:UUID"),
          studio(
              "thread.merge", "", "from:ID to:ID from-head:ID to-head:ID message:MESSAGE key:UUID"),
          studio("thread.compact", "ID", "head:ID"),
          studio("thread.stop", "ID", "control:ID key:UUID"),
          studio("thread.abandon", "ID", "execution:ID expect-version:VERSION"),
          studio("thread.yolo", "ID", "enabled:BOOL expect-version:VERSION"),
          studio("thread.cancel-job", "ID", "control:ID job:ID"),
          studio("thread.approve", "ID", "interaction:ID key:UUID"),
          studio("thread.deny", "ID", "interaction:ID key:UUID"),
          studio("thread.answer", "ID", "interaction:ID answers:ANSWERS key:UUID"),
          studio("thread.decline", "ID", "interaction:ID key:UUID"),
          studio("workspace.inspect", "ID?", ""),
          studio("workspace.checkpoint", "ID?", "entry:ID"),
          studio("workspace.diff", "ID?", "from:ID to:ID"),
          studio("workspace.rebuild", "ID", "confirmation:TOKEN?"),
          studio("schedule.list", "", "limit:LIMIT? from:ID?"),
          studio("schedule.info", "ID", ""),
          studio(
              "schedule.create",
              "",
              "title:TEXT message:MESSAGE enabled:BOOL? trigger:JSON time-zone:TEXT agent:ID target:TARGET thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? key:UUID"),
          studio(
              "schedule.modify",
              "ID",
              "expect-version:VERSION title:TEXT? message:MESSAGE? trigger:JSON? time-zone:TEXT? agent:ID? target:TARGET? thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH?"),
          studio("schedule.enable", "ID", "expect-version:VERSION"),
          studio("schedule.disable", "ID", "expect-version:VERSION"),
          studio("schedule.remove", "ID", "expect-version:VERSION"));

  private ExecutionCallOperations() {}

  /** Studio operations (including forwarded MCP) require process.exec or local-agent. */
  public static boolean usesStudioExecutionCapability(String operation) {
    return STUDIO.containsKey(operation)
        || "mcp.list".equals(operation)
        || "mcp.call".equals(operation);
  }

  static boolean isStudioMessageValue(String operation, List<String> args, int index) {
    Syntax syntax = STUDIO.get(operation);
    if (syntax == null) {
      return false;
    }
    int offset = syntax.subjectCount(args);
    return index > offset && (index - offset) % 2 == 1 && "--message".equals(args.get(index - 1));
  }

  static void validateArguments(String operation, List<String> args) {
    boolean valid =
        switch (operation) {
          case "env.exec", "env.cp" -> validEnvironmentCall(operation, args);
          case "resource.download" -> args.size() == 1
              && ResourceRef.fileToken(args.getFirst()) != null;
          case "mcp.list", "mcp.call" -> true; // Validated together with plugin transfer metadata.
          default -> {
            Syntax syntax = STUDIO.get(operation);
            yield syntax != null && validStudioCall(operation, syntax, args);
          }
        };
    if (!valid) {
      throw new ControlProtocolException("executionCall.operation or arguments are invalid");
    }
  }

  private static boolean validEnvironmentCall(String operation, List<String> args) {
    if (args.isEmpty()) {
      return false;
    }
    boolean copy = "env.cp".equals(operation);
    return switch (args.getFirst()) {
      case "start" -> args.size() == (copy ? 6 : 4)
          && canonicalUuid(args.get(1))
          && validValue("ID", args.get(2))
          && (copy
              ? validValue("ID", args.get(3))
                  && !args.get(2).equals(args.get(3))
                  && absolutePath(args.get(4))
                  && absolutePath(args.get(5))
              : absolutePath(args.get(3)));
      case "status", "not-started" -> args.size() == 2
          && (validValue("ID", args.get(1)) || canonicalUuid(args.get(1)));
      case "publish-local" -> copy && args.size() == 2 && validValue("ID", args.get(1));
      default -> false;
    };
  }

  private static boolean validStudioCall(String operation, Syntax syntax, List<String> args) {
    if (!syntax.validSubject(args)) {
      return false;
    }
    int offset = syntax.subjectCount(args);
    if (offset == 0 && (operation.equals("space.list") || operation.equals("user.list"))) {
      return args.isEmpty();
    }
    if ((args.size() - offset) % 2 != 0) {
      return false;
    }
    var flags = new HashMap<String, String>();
    for (int i = offset; i < args.size(); i += 2) {
      String flag = args.get(i);
      if (!flag.startsWith("--") || flags.putIfAbsent(flag.substring(2), args.get(i + 1)) != null) {
        return false;
      }
    }
    int matched = 0;
    for (String option : syntax.options()) {
      int colon = option.indexOf(':');
      String name = option.substring(0, colon);
      String kind = option.substring(colon + 1);
      String value = flags.get(name);
      if (value == null) {
        if (!kind.endsWith("?")) {
          return false;
        }
      } else {
        if (!validValue(kind, value)) {
          return false;
        }
        matched++;
      }
    }
    if (matched != flags.size()
        || (flags.containsKey("before") && flags.containsKey("after"))
        || ("EXISTING".equals(flags.get("workspace-mode")) != flags.containsKey("cwd"))) {
      return false;
    }
    return switch (operation) {
      case "thread.history" -> !(flags.containsKey("from") && flags.containsKey("around"));
      case "thread.send" -> flags.containsKey("control")
          ? !flags.containsKey("head") && !flags.containsKey("agent") && !flags.containsKey("model")
          : flags.containsKey("head") && flags.containsKey("agent");
      case "thread.merge" -> !flags.get("from").equals(flags.get("to"));
      case "schedule.create", "schedule.modify" -> validScheduleTarget(flags);
      default -> true;
    };
  }

  private static boolean validScheduleTarget(Map<String, String> flags) {
    String target = flags.getOrDefault("target", "");
    return flags.size() > 1
        && ((target.equals("CONTINUE") || target.equals("BRANCH")) == flags.containsKey("thread"))
        && (target.equals("NEW_SESSION")
            ? flags.containsKey("environment") && flags.containsKey("workspace-mode")
            : !flags.containsKey("parent")
                && !flags.containsKey("environment")
                && !flags.containsKey("workspace-mode"));
  }

  private static boolean validValue(String kind, String value) {
    if (value.isBlank()) {
      return false;
    }
    if (kind.endsWith("?")) {
      kind = kind.substring(0, kind.length() - 1);
    }
    return switch (kind) {
      case "ID" -> positiveId(value);
      case "CURSOR" -> {
        int separator = value.indexOf(':');
        yield separator > 0
            && inRange(value.substring(0, separator), 0, Long.MAX_VALUE)
            && positiveId(value.substring(separator + 1));
      }
      case "VERSION" -> inRange(value, 0, Long.MAX_VALUE);
      case "LIMIT" -> inRange(value, 1, 100);
      case "SECONDS" -> inRange(value, 0, 15);
      case "UUID" -> canonicalUuid(value);
      case "SPACE_TARGET" -> switch (value) {
        case "topics", "agents", "environments" -> true;
        default -> positiveId(value);
      };
      case "USER_TARGET" -> value.equals("agents") || value.equals("environments");
      case "THREAD_SCOPE" -> value.equals("topics") || positiveId(value);
      case "PARENT" -> value.equals("root") || positiveId(value);
      case "MODE" -> value.equals("MANAGED") || value.equals("EXISTING");
      case "TARGET" -> value.equals("CONTINUE")
          || value.equals("BRANCH")
          || value.equals("NEW_SESSION");
      case "ABS_PATH" -> absolutePath(value);
      case "BOOL" -> value.equals("true") || value.equals("false");
      case "SWITCH" -> value.equals("true");
      case "JSON" -> validJsonObject(value);
      case "ANSWERS" -> validAnswers(value);
      case "IDS" -> {
        for (String part : value.split(",", -1)) {
          if (!positiveId(part)) {
            yield false;
          }
        }
        yield true;
      }
      case "TEXT", "NAME", "MESSAGE", "QUERY", "TOKEN" -> true;
      default -> throw new IllegalStateException("Unknown execution operand kind");
    };
  }

  private static boolean validAnswers(String value) {
    try {
      var wrapped = JsonValues.readTree(value);
      var answers = wrapped.path("answers");
      return wrapped.isObject() && wrapped.size() == 1 && (answers.isArray() || answers.isObject());
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean validJsonObject(String value) {
    try {
      requireJsonObject(true, value, "executionCall.args", 4096 * 4);
      return true;
    } catch (ControlProtocolException invalid) {
      return false;
    }
  }

  private static boolean positiveId(String value) {
    try {
      return DecimalLongs.parsePositive(value, "id") > 0;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean inRange(String value, long min, long max) {
    try {
      long number = DecimalLongs.parseNonNegative(value, "value");
      return number >= min && number <= max;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean canonicalUuid(String value) {
    return Uuids.parseCanonicalOrNull(value) != null;
  }

  private static boolean absolutePath(String value) {
    return value.startsWith("/")
        || DaemonWorkdirSyntax.isAbsolutePath(value, DaemonOperatingSystem.WINDOWS);
  }

  private static Map.Entry<String, Syntax> studio(
      String operation, String subject, String options) {
    return Map.entry(
        operation,
        new Syntax(subject, options.isEmpty() ? List.of() : List.of(options.split(" "))));
  }

  private record Syntax(String subject, List<String> options) {
    int subjectCount(List<String> args) {
      return !subject.isEmpty() && !args.isEmpty() && !args.getFirst().startsWith("-") ? 1 : 0;
    }

    boolean validSubject(List<String> args) {
      return subjectCount(args) == 0
          ? subject.isEmpty() || subject.endsWith("?")
          : validValue(subject, args.getFirst());
    }
  }
}
