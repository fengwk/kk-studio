package fun.fengwk.kkstudio.platform.daemon.transport;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;

/** Studio's build-time copy of the managed runtime manifest; no daemon-supplied defaults. */
final class ManagedRuntimeManifest {
  private static final String RESOURCE = "/kk-studio-managed-runtime.json";

  private ManagedRuntimeManifest() {}

  static String codeServerBuild() {
    try (var input = ManagedRuntimeManifest.class.getResourceAsStream(RESOURCE)) {
      return input == null ? null : readCodeServerBuild(input);
    } catch (IOException | RuntimeException failure) {
      System.getLogger(ManagedRuntimeManifest.class.getName())
          .log(
              System.Logger.Level.WARNING,
              "Managed runtime manifest is invalid; IDE capability is unavailable");
      return null;
    }
  }

  static String readCodeServerBuild(InputStream input) throws IOException {
    var version = JsonMapper.builder().build().readTree(input).path("codeServerVersion");
    String build = version.isTextual() ? version.asString() : "";
    if (build.isBlank() || !build.equals(build.strip())) {
      throw new IOException("Invalid codeServerVersion in managed runtime manifest");
    }
    return build;
  }
}
