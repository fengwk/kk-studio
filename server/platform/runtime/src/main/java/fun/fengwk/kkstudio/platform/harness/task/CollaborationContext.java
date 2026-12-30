package fun.fengwk.kkstudio.platform.harness.task;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The same non-secret collaboration and kk-cli facts feed both driver prompts. */
public record CollaborationContext(
    @JsonFormat(shape = JsonFormat.Shape.STRING) @Nullable Long spaceId,
    @Nullable String spaceTitle,
    @JsonFormat(shape = JsonFormat.Shape.STRING) Long sessionId,
    @JsonFormat(shape = JsonFormat.Shape.STRING) Long threadId,
    CurrentEnvironmentContext environment,
    @Nullable String architecture,
    @Nullable String cwd,
    List<String> mcpServers,
    List<String> pluginNames) {

  public CollaborationContext {
    mcpServers = List.copyOf(mcpServers);
    pluginNames = List.copyOf(pluginNames);
  }

  public static CollaborationContext internal(Long sessionId, Long threadId) {
    return new CollaborationContext(
        null,
        null,
        sessionId,
        threadId,
        CurrentEnvironmentContext.none(),
        null,
        null,
        List.of(),
        List.of());
  }

  Map<String, Object> values() {
    String os =
        environment.operatingSystem() == null
            ? "unknown"
            : environment.operatingSystem().wireValue();
    String arch = architecture == null ? "unknown" : architecture;
    return Map.of(
        "chatSpace", spaceId == null ? false : line(spaceTitle) + " (" + spaceId + ")",
        "sessionId", sessionId.toString(),
        "threadId", threadId.toString(),
        "environment",
            environment.environmentId() == null
                ? false
                : line(environment.environmentName())
                    + " ("
                    + environment.environmentId()
                    + ", "
                    + os
                    + "/"
                    + arch
                    + ")",
        "cwd", cwd == null ? false : line(cwd));
  }

  /** Only facts that remain stable for a native session binding. */
  Map<String, Object> localValues() {
    var values = new HashMap<>(values());
    values.remove("chatSpace");
    String os =
        environment.operatingSystem() == null
            ? "unknown"
            : environment.operatingSystem().wireValue();
    String arch = architecture == null ? "unknown" : architecture;
    values.put(
        "environment",
        environment.environmentId() == null
            ? false
            : environment.environmentId() + " (" + os + "/" + arch + ")");
    return Map.copyOf(values);
  }

  Map<String, Object> cliValues() {
    return Map.of(
        "mcpServers", names(mcpServers, "; "),
        "plugins", names(pluginNames, ", "));
  }

  private static Object names(List<String> values, String delimiter) {
    return values.isEmpty()
        ? false
        : String.join(delimiter, values.stream().map(CollaborationContext::line).toList());
  }

  static String mcpServer(String name, @Nullable String description) {
    return description == null || description.isBlank() ? name : name + ": " + description;
  }

  private static String line(String value) {
    return value
        .replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace("\u0085", "\\u0085")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029");
  }
}
