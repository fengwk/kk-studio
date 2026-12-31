package fun.fengwk.kkstudio.harness.api.tool;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputNormalizer;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.environment.capability.ShellTimeouts;
import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.harness.tool.ToolCall;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 执行参数的唯一归一化入口；返回副本，绝不改变历史调用。 */
public final class ToolArgumentCanonicalizer {
  private static final Set<String> PATH_TOOLS =
      Set.of(
          BuiltinTools.READ,
          BuiltinTools.WRITE,
          BuiltinTools.EDIT,
          BuiltinTools.GREP,
          BuiltinTools.FIND);

  private ToolArgumentCanonicalizer() {}

  public static InputSchema modelSchema(String name, InputSchema schema) {
    if (!PATH_TOOLS.contains(name) && !BuiltinTools.SHELL.equals(name)) {
      return schema;
    }
    var properties = new LinkedHashMap<>(schema.properties());
    properties.put(
        "workdir",
        new StringSchema(
            "Absolute or relative working directory for this call. Defaults to the current execution working directory. Relative paths resolve against that directory."));
    if (properties.containsKey("path")) {
      properties.put("path", new StringSchema(pathDescription(name)));
    }
    if (BuiltinTools.SHELL.equals(name)) {
      properties.put(
          "background",
          new BooleanSchema("Start a managed background command; defaults to false."));
      properties.put(
          "title", new StringSchema("Optional background job title, at most 200 characters."));
      properties.put(
          "timeout_seconds",
          new IntegerSchema(
              "Positive timeout in seconds. Defaults to "
                  + ShellTimeouts.FOREGROUND_DEFAULT.toSeconds()
                  + ", or "
                  + ShellTimeouts.BACKGROUND_DEFAULT.toSeconds()
                  + " with background. Maximum "
                  + ShellTimeouts.MAX.toSeconds()
                  + ". At the limit, termination of the command and its process tree is requested."));
    }
    var required = new LinkedHashSet<>(schema.required());
    required.remove("workdir");
    if (BuiltinTools.GREP.equals(name) || BuiltinTools.FIND.equals(name)) {
      required.remove("path");
    }
    return new InputSchema(
        schema.description(), properties, required, schema.additionalProperties());
  }

  private static String pathDescription(String tool) {
    return switch (tool) {
      case BuiltinTools
          .READ -> "File or directory path, absolute or relative to workdir, or a `resource://files/<uuid>` URI.";
      case BuiltinTools
          .GREP -> "File or focused directory to search, absolute or relative to workdir. Defaults to workdir. Avoid `/` and the home directory.";
      case BuiltinTools
          .FIND -> "Focused directory to search, absolute or relative to workdir. Defaults to workdir. Avoid `/` and the home directory.";
      default -> "Text file path, absolute or relative to workdir.";
    };
  }

  public static ToolCall canonicalize(ToolCall raw, ToolBinding binding) {
    if (!raw.toolName().equals(binding.descriptor().name())) {
      throw new IllegalArgumentException("toolName does not match descriptor");
    }
    boolean pathTool = PATH_TOOLS.contains(raw.toolName());
    boolean shell = BuiltinTools.SHELL.equals(raw.toolName());
    boolean task = BuiltinTools.TASK.equals(raw.toolName());
    InputSchema schema = binding.descriptor().inputSchema();
    ObjectNode args = (ObjectNode) JsonValues.readTree(raw.argumentsJson());
    if (pathTool && schema.properties().containsKey("path") && !args.has("path")) {
      List<String> aliases =
          List.of("file", "filePath", "file_path").stream().filter(args::has).toList();
      if (aliases.size() == 1) {
        String alias = aliases.getFirst();
        args.set("path", args.remove(alias));
      }
    }
    if (shell) {
      schema = modelSchema(raw.toolName(), schema);
      if (args.has("timeout_seconds")) {
        shellTimeoutSeconds(args.get("timeout_seconds"));
      }
    }
    String normalized = InputNormalizer.normalize(JsonValues.write(args), schema);
    InputValidator.validate(normalized, schema);
    args = (ObjectNode) JsonValues.readTree(normalized);
    if (BuiltinTools.READ.equals(raw.toolName())) {
      ReadWindowArguments.parse(args);
    }
    if (shell) {
      boolean background = args.path("background").asBoolean(false);
      args.put("background", background);
      if (background) {
        String title =
            args.has("title")
                ? args.path("title").asText()
                : args.path("command")
                    .asText()
                    .lines()
                    .filter(line -> !line.isBlank())
                    .findFirst()
                    .orElse("Shell command");
        if (!args.has("title")) {
          title = JobTitles.truncate(title);
        }
        args.put("title", JobTitles.normalize(title));
      } else {
        args.remove("title");
      }
      if (!args.has("timeout_seconds")) {
        var timeout =
            background ? ShellTimeouts.BACKGROUND_DEFAULT : ShellTimeouts.FOREGROUND_DEFAULT;
        args.put("timeout_seconds", timeout.toSeconds());
      }
    }
    if (pathTool || shell) {
      String base = binding.workdir();
      String cwd = base;
      if (args.has("workdir")) {
        cwd = resolve(base, args.path("workdir").asText());
      }
      if (pathTool) {
        if (args.has("path")) {
          args.put("path", resolve(cwd, args.path("path").asText()));
        } else if ((BuiltinTools.GREP.equals(raw.toolName())
                || BuiltinTools.FIND.equals(raw.toolName()))
            && cwd != null) {
          args.put("path", cwd);
        }
        args.remove("workdir");
      } else if (cwd != null) {
        args.put("workdir", cwd);
      }
    }
    if (shell || task) {
      String path = NullCharacters.firstNullPath(args).orElse(null);
      if (path != null) {
        String field = path.isEmpty() ? "$" : "$." + path;
        throw new IllegalArgumentException(
            "argumentsJson does not match inputSchema: " + field + " must not contain NUL");
      }
    }
    return new ToolCall(raw.id(), raw.toolName(), JsonValues.write(args));
  }

  /** 校验显式 Shell 超时，不将数字字符串、小数或 null 当作整数。 */
  public static long shellTimeoutSeconds(JsonNode explicit) {
    if (!explicit.isIntegralNumber()) {
      throw new IllegalArgumentException("timeout_seconds must be an integer");
    }
    if (explicit.bigIntegerValue().signum() <= 0) {
      throw new IllegalArgumentException("timeout_seconds must be positive");
    }
    if (!explicit.canConvertToLong() || explicit.longValue() > ShellTimeouts.MAX.toSeconds()) {
      throw new IllegalArgumentException(
          "timeout_seconds must not exceed " + ShellTimeouts.MAX.toSeconds());
    }
    return explicit.longValue();
  }

  /** 归一化 shell 参数中只供 Server 编排使用的字段不下发给 {@code process.exec}。 */
  public static String processArguments(String canonicalShellArguments) {
    ObjectNode process = (ObjectNode) JsonValues.readTree(canonicalShellArguments);
    process.remove("background");
    process.remove("title");
    return JsonValues.write(process);
  }

  private static String resolve(String base, String path) {
    try {
      return LexicalTargetPath.resolve(
          base == null && LexicalTargetPath.isAbsolute(path) ? "/" : base, path);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException(
          invalid.getMessage()
              + "; use an absolute path or a relative path under the selected Environment workdir",
          invalid);
    }
  }
}
