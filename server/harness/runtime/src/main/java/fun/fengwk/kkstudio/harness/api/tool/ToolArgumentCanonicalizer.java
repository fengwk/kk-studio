package fun.fengwk.kkstudio.harness.api.tool;

import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputNormalizer;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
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
          BuiltinTools.FIND,
          BuiltinTools.LSP_GOTO_DEFINITION,
          BuiltinTools.LSP_WORKSPACE_SYMBOLS,
          BuiltinTools.LSP_JAVA_DECOMPILE);

  private ToolArgumentCanonicalizer() {}

  public static InputSchema modelSchema(String name, InputSchema schema) {
    if (!PATH_TOOLS.contains(name) && !BuiltinTools.SHELL.equals(name)) {
      return schema;
    }
    var properties = new LinkedHashMap<>(schema.properties());
    properties.put(
        "workdir",
        new StringSchema(
            "Working directory, absolute or relative to the frozen execution directory."));
    if (properties.containsKey("path")) {
      properties.put(
          "path", new StringSchema("File or directory path, absolute or relative to workdir."));
    }
    if (BuiltinTools.LSP_JAVA_DECOMPILE.equals(name)) {
      properties.put(
          "target",
          new StringSchema(
              "A jdt:// URI or output line containing one, a file:// URI, or an absolute or workdir-relative .class path."));
    }
    if (BuiltinTools.SHELL.equals(name)) {
      properties.put(
          "background",
          new BooleanSchema("Start a managed background command; defaults to false."));
      properties.put(
          "title", new StringSchema("Optional background job title, at most 200 characters."));
    }
    var required = new LinkedHashSet<>(schema.required());
    required.remove("workdir");
    if (BuiltinTools.GREP.equals(name) || BuiltinTools.FIND.equals(name)) {
      required.remove("path");
    }
    return new InputSchema(
        schema.description(), properties, required, schema.additionalProperties());
  }

  public static ToolCall canonicalize(ToolCall raw, ToolBinding binding) {
    if (!raw.toolName().equals(binding.descriptor().name())) {
      throw new IllegalArgumentException("toolName does not match descriptor");
    }
    boolean builtin = BuiltinTools.CONTRIBUTOR_ID.equals(binding.contributor().contributorId());
    boolean pathTool = builtin && PATH_TOOLS.contains(raw.toolName());
    boolean shell = builtin && BuiltinTools.SHELL.equals(raw.toolName());
    boolean task = builtin && BuiltinTools.TASK.equals(raw.toolName());
    InputSchema schema = binding.descriptor().inputSchema();
    ObjectNode args = (ObjectNode) JsonValues.readTree(raw.argumentsJson());
    if (schema.properties().containsKey("path") && !args.has("path")) {
      List<String> aliases =
          List.of("file", "filePath", "file_path").stream().filter(args::has).toList();
      if (aliases.size() == 1) {
        String alias = aliases.getFirst();
        args.set("path", args.remove(alias));
      }
    }
    if (shell) {
      schema = modelSchema(raw.toolName(), schema);
    }
    String normalized = InputNormalizer.normalize(JsonValues.write(args), schema);
    InputValidator.validate(normalized, schema);
    args = (ObjectNode) JsonValues.readTree(normalized);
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
        args.put("timeout_seconds", background ? 1800 : 120);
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
        if (BuiltinTools.LSP_JAVA_DECOMPILE.equals(raw.toolName()) && args.has("target")) {
          String target = args.path("target").asText();
          if (!target.contains("jdt://")) {
            args.put("target", resolve(cwd, target));
          }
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
