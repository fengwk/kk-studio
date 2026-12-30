package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireJsonObject;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The fixed execution-call vocabulary. Authorization and effects stay with the handlers. */
public final class ExecutionCallOperations {
  // Mirrors studio_operations.go. Write keys are supplied by the CLI and required on the wire.
  private static final Map<String, Syntax> STUDIO = studioOperations();

  private static Map<String, Syntax> studioOperations() {
    var operations = new HashMap<String, Syntax>();
    operations.put("cli.capabilities", syntax("", ""));
    operations.put("user.show", syntax("", "", "READ"));
    operations.put("user.space.list", syntax("", "", "READ"));
    operations.put("user.space.create", syntax("", "name:NAME", "ORGANIZE"));
    operations.put("user.provider.models", syntax("ID", "", "READ"));
    operations.put(
        "user.skill-package.update", syntax("ID", "expect-version:VERSION", "MANAGE_RESOURCE"));
    operations.put("user.agent.share", syntax("ID", "user:ID", "SHARE"));
    operations.put("user.agent.unshare", syntax("ID", "user:ID", "SHARE"));
    operations.put("user.environment.share", syntax("ID", "user:ID confirmation:UUID?", "SHARE"));
    operations.put("user.environment.unshare", syntax("ID", "user:ID", "SHARE"));
    operations.put("user.environment.sync", syntax("ID", "", "MANAGE_RESOURCE"));
    operations.put("user.environment.logs", syntax("ID", "", "READ"));
    operations.put("user.plugin.list", syntax("", "", "READ"));
    operations.put("user.plugin.show", syntax("TEXT", "", "READ"));
    operations.put(
        "user.plugin.edit", syntax("TEXT", "data:JSON expect-version:VERSION", "MANAGE_RESOURCE"));
    operations.put(
        "user.plugin.enable", syntax("TEXT", "expect-version:VERSION", "MANAGE_RESOURCE"));
    operations.put(
        "user.plugin.disable", syntax("TEXT", "expect-version:VERSION", "MANAGE_RESOURCE"));
    operations.put("schedule.list", syntax("", "limit:LIMIT? from:ID?", "READ"));
    operations.put("schedule.info", syntax("ID", "", "READ"));
    operations.put(
        "schedule.create",
        syntax(
            "",
            "title:TEXT message:MESSAGE enabled:BOOL? trigger:JSON time-zone:TEXT agent:ID target:TARGET thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? key:UUID space:ID?",
            "MANAGE_SCHEDULE"));
    operations.put(
        "schedule.modify",
        syntax(
            "ID",
            "expect-version:VERSION title:TEXT? message:MESSAGE? trigger:JSON? time-zone:TEXT? agent:ID? target:TARGET? thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? space:ID?",
            "MANAGE_SCHEDULE"));
    operations.put("schedule.enable", syntax("ID", "expect-version:VERSION", "MANAGE_SCHEDULE"));
    operations.put("schedule.disable", syntax("ID", "expect-version:VERSION", "MANAGE_SCHEDULE"));
    operations.put(
        "schedule.remove",
        syntax("ID", "expect-version:VERSION confirmation:UUID?", "MANAGE_SCHEDULE", "DELETE"));
    operations.put("schedule.run", syntax("ID", "key:UUID", "MANAGE_SCHEDULE"));
    operations.put("schedule.history", syntax("ID", "from:ID? limit:LIMIT?", "READ"));
    operations.put("space.show", syntax("ID?", "", "READ"));
    operations.put("space.rename", syntax("ID", "name:NAME expect-version:VERSION", "ORGANIZE"));
    operations.put(
        "space.transfer",
        syntax("ID", "user:ID expect-version:VERSION confirmation:UUID?", "SHARE"));
    operations.put(
        "space.delete",
        syntax("ID", "expect-version:VERSION confirmation:UUID?", "ORGANIZE", "DELETE"));
    operations.put("space.member.list", syntax("", "space:ID?", "READ"));
    operations.put("space.member.add", syntax("ID", "space:ID?", "SHARE"));
    operations.put("space.member.remove", syntax("ID", "space:ID?", "SHARE"));
    operations.put("space.list", syntax("ID?", "space:ID? from:ID? limit:LIMIT?", "READ"));
    operations.put("folder.show", syntax("ID", "space:ID?", "READ"));
    operations.put("folder.create", syntax("", "name:NAME parent:PARENT? space:ID?", "ORGANIZE"));
    operations.put(
        "folder.rename", syntax("ID", "name:NAME expect-name:NAME space:ID?", "ORGANIZE"));
    operations.put(
        "folder.move",
        syntax("ID", "to:PARENT expect-parent:PARENT before:ID? after:ID? space:ID?", "ORGANIZE"));
    operations.put("session.show", syntax("ID", "space:ID?", "READ"));
    operations.put(
        "session.create",
        syntax(
            "",
            "title:TEXT agent:ID environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID space:ID?",
            "COLLABORATE"));
    operations.put(
        "session.rename", syntax("ID", "title:TEXT expect-title:TEXT space:ID?", "ORGANIZE"));
    operations.put(
        "session.move",
        syntax("ID", "to:PARENT expect-parent:PARENT before:ID? after:ID? space:ID?", "ORGANIZE"));
    operations.put(
        "folder.remove", syntax("ID", "space:ID? confirmation:UUID?", "ORGANIZE", "DELETE"));
    operations.put("thread.list", syntax("ID?", "", "READ"));
    operations.put("thread.status", syntax("ID?", "", "READ"));
    operations.put(
        "thread.branch", syntax("ID", "at:ID name:NAME message:MESSAGE key:UUID", "COLLABORATE"));
    operations.put(
        "session.fork",
        syntax(
            "ID",
            "at:ID title:TEXT environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID",
            "COLLABORATE"));
    operations.put("thread.rename", syntax("ID", "name:NAME expect-name:NAME", "COLLABORATE"));
    operations.put("thread.delete", syntax("ID", "confirmation:UUID?", "COLLABORATE", "DELETE"));
    operations.put(
        "thread.send",
        syntax(
            "ID",
            "message:MESSAGE control:ID? head:ID? agent:ID? model:TEXT? attachments:IDS? key:UUID",
            "COLLABORATE"));
    operations.put(
        "thread.history", syntax("ID?", "from:ID? around:ID? limit:LIMIT? detail:SWITCH?", "READ"));
    operations.put(
        "thread.search", syntax("QUERY", "in:THREAD_SCOPE? from:ID? limit:LIMIT?", "READ"));
    operations.put("session.export", syntax("ID?", "", "READ"));
    operations.put("thread.compact", syntax("ID", "head:ID", "COLLABORATE"));
    operations.put("thread.jobs", syntax("ID?", "", "READ"));
    operations.put("thread.cancel-job", syntax("ID", "control:ID job:ID", "COLLABORATE"));
    operations.put("thread.interactions", syntax("ID?", "cursor:CURSOR?", "READ"));
    operations.put("thread.execution", syntax("ID?", "", "READ"));
    operations.put("thread.wait", syntax("ID", "key:UUID timeout:SECONDS?", "READ"));
    operations.put("thread.stop", syntax("ID", "control:ID key:UUID", "COLLABORATE"));
    operations.put(
        "thread.abandon", syntax("ID", "execution:ID expect-version:VERSION", "COLLABORATE"));
    operations.put("thread.agents", syntax("ID?", "", "READ"));
    operations.put("thread.agent", syntax("ID?", "", "READ"));
    operations.put("thread.models", syntax("ID?", "", "READ"));
    operations.put("thread.model", syntax("ID?", "", "READ"));
    operations.put("thread.approve", syntax("ID", "interaction:ID key:UUID", "COLLABORATE"));
    operations.put("thread.deny", syntax("ID", "interaction:ID key:UUID", "COLLABORATE"));
    operations.put(
        "thread.answer", syntax("ID", "interaction:ID answers:ANSWERS key:UUID", "COLLABORATE"));
    operations.put("thread.decline", syntax("ID", "interaction:ID key:UUID", "COLLABORATE"));
    operations.put("workspace.inspect", syntax("ID?", "", "READ"));
    operations.put("workspace.checkpoint", syntax("ID?", "entry:ID", "READ"));
    operations.put("workspace.diff", syntax("ID?", "from:ID to:ID", "READ"));
    operations.put("workspace.rebuild", syntax("ID", "confirmation:TOKEN?", "COLLABORATE"));
    operations.put("workspace.compare", syntax("ID", "head:ID", "READ"));
    operations.put("environment.list", syntax("", "", "READ"));
    operations.put("environment.show", syntax("ID", "", "READ"));
    for (String resource :
        List.of(
            "agent", "environment", "provider", "model", "model-group", "skill-package", "mcp")) {
      String prefix = "user." + resource + ".";
      String manage = resource.equals("agent") ? "MANAGE_AGENT" : "MANAGE_RESOURCE";
      operations.put(prefix + "list", syntax("", "", "READ"));
      operations.put(prefix + "show", syntax("ID", "", "READ"));
      operations.put(prefix + "create", syntax("", "data:JSON", manage));
      operations.put(prefix + "edit", syntax("ID", "data:JSON expect-version:VERSION", manage));
      operations.put(
          prefix + "delete",
          syntax("ID", "expect-version:VERSION confirmation:UUID?", manage, "DELETE"));
    }
    return Map.copyOf(operations);
  }

  private static final Map<String, Set<String>> TOOLS =
      Map.ofEntries(
          Map.entry("env.cp", Set.of("COLLABORATE")),
          Map.entry("env.exec", Set.of("COLLABORATE")),
          Map.entry("resource.download", Set.of("READ")),
          Map.entry("lsp.list", Set.of("READ")),
          Map.entry("lsp.install", Set.of("MANAGE_RESOURCE")),
          Map.entry("lsp.uninstall", Set.of("MANAGE_RESOURCE")),
          Map.entry("lsp.goto-definition", Set.of("READ")),
          Map.entry("lsp.workspace-symbols", Set.of("READ")),
          Map.entry("lsp.java-decompile", Set.of("READ")),
          Map.entry("mcp.list", Set.of("READ")),
          Map.entry("mcp.call", Set.of("COLLABORATE")),
          Map.entry("skill.list", Set.of("READ")));

  /** Public operations only. All returned permissions are required; absent means not public. */
  public static Optional<Set<String>> requiredPermissions(String operation) {
    Syntax syntax = STUDIO.get(operation);
    return Optional.ofNullable(syntax == null ? TOOLS.get(operation) : syntax.permissions())
        .filter(permissions -> !permissions.isEmpty());
  }

  public static Set<String> publicOperations() {
    var operations = new HashSet<>(TOOLS.keySet());
    STUDIO.forEach(
        (operation, syntax) -> {
          if (!syntax.permissions().isEmpty()) {
            operations.add(operation);
          }
        });
    return Set.copyOf(operations);
  }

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
    if ((args.size() - offset) % 2 != 0) {
      return false;
    }
    var flags = new HashMap<String, String>();
    for (int i = offset; i < args.size(); i += 2) {
      String flag = args.get(i);
      if (flag.equals("--confirmation") && i + 2 != args.size()) {
        return false;
      }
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

  private static Syntax syntax(String subject, String options, String... permissions) {
    return new Syntax(
        subject, options.isEmpty() ? List.of() : List.of(options.split(" ")), Set.of(permissions));
  }

  private record Syntax(String subject, List<String> options, Set<String> permissions) {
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
