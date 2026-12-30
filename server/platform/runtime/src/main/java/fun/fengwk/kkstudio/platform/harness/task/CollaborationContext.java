package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/** Environment facts for the platform prompt, without location identifiers or service catalogs. */
public record CollaborationContext(
    CurrentEnvironmentContext environment, @Nullable String architecture, @Nullable String cwd) {

  boolean hasFacts() {
    return environment.operatingSystem() != null || architecture != null || cwd != null;
  }

  Map<String, Object> values() {
    var os = environment.operatingSystem();
    return Map.of(
        "os", os == null ? false : os.wireValue(),
        "arch", architecture == null ? false : line(architecture),
        "cwd", cwd == null ? false : line(cwd));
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
