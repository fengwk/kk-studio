package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The same non-secret collaboration and kk-cli facts feed both driver prompts. */
public record CollaborationContext(
    @Nullable UUID spaceId,
    @Nullable String spaceTitle,
    UUID sessionId,
    UUID threadId,
    CurrentEnvironmentContext environment,
    @Nullable String architecture,
    @Nullable String cwd,
    List<String> mcpServerNames,
    List<String> pluginNames) {

  public CollaborationContext {
    mcpServerNames = List.copyOf(mcpServerNames);
    pluginNames = List.copyOf(pluginNames);
  }

  public static CollaborationContext internal(UUID sessionId, UUID threadId) {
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

  Map<String, Object> cliValues() {
    return Map.of(
        "mcpServers", names(mcpServerNames),
        "plugins", names(pluginNames));
  }

  private static Object names(List<String> values) {
    return values.isEmpty()
        ? false
        : String.join(", ", values.stream().map(CollaborationContext::line).toList());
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
