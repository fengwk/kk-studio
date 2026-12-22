package fun.fengwk.kkstudio.harness.api.tool;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.harness.tool.ToolArgumentCanonicalizer;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Lexical identity shared by mutation dispatch and read projections; never resolves filesystem
 * links.
 */
public final class ToolFileMutationOrder {

  private ToolFileMutationOrder() {}

  /**
   * Returns a key only for bound Environment edit/write calls with a normalizable absolute path.
   */
  public static Optional<Key> key(ToolInvocation invocation) {
    Objects.requireNonNull(invocation, "invocation");
    if (invocation.binding() == null || invocation.binding().environmentId() == null) {
      return Optional.empty();
    }
    String toolName = invocation.call().toolName();
    if (!"edit".equals(toolName) && !"write".equals(toolName)) {
      return Optional.empty();
    }
    try {
      var arguments =
          JsonValues.readTree(
              ToolArgumentCanonicalizer.canonicalize(invocation.call(), invocation.binding())
                  .argumentsJson());
      if (!arguments.isObject() || !arguments.path("path").isTextual()) {
        return Optional.empty();
      }
      String path = arguments.path("path").textValue();
      String normalized = normalize(path);
      return normalized == null
          ? Optional.empty()
          : Optional.of(new Key(invocation.binding().environmentId(), normalized));
    } catch (IllegalArgumentException ignored) {
      return Optional.empty();
    }
  }

  private static String normalize(String path) {
    if (path == null || path.isEmpty() || path.indexOf('\0') >= 0) {
      return null;
    }
    if (!LexicalTargetPath.isAbsolute(path)) {
      return null;
    }
    String normalized = LexicalTargetPath.resolve("/", path);
    if (normalized.length() > 1 && normalized.endsWith("/")) {
      normalized = normalized.substring(0, normalized.length() - 1);
    }
    boolean windows = normalized.startsWith("//") || normalized.charAt(0) != '/';
    return windows ? normalized.toLowerCase(Locale.ROOT) : normalized;
  }

  public record Key(EnvironmentId environmentId, String path) {
    public Key {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(path, "path");
    }
  }
}
