package fun.fengwk.kkstudio.web.environment;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * A real language-server process for one Environment; it answers and records definition queries.
 */
public final class FakeLanguageServer {

  private static final String SCRIPT = "fake-language-server.mjs";

  private final Path node;
  private final Path script;
  private final Path queries;

  public FakeLanguageServer(Path directory, Path node) throws IOException {
    this.node = node;
    this.script = directory.resolve(SCRIPT);
    this.queries = directory.resolve("queries");
    try (var source = FakeLanguageServer.class.getResourceAsStream(SCRIPT)) {
      assertNotNull(source, SCRIPT);
      Files.copy(source, script);
    }
  }

  /** Environment configuration that serves Java files from this process. */
  public Map<String, Object> daemonConfig() {
    var server =
        Map.of(
            "command", List.of(node.toString(), script.toString(), queries.toString()),
            "extensions", List.of(".java"));
    return Map.of("lsp", Map.of("servers", Map.of("fake", server)));
  }

  /** Zero-based positions received so far, as {@code line:character}. */
  public List<String> queries() throws IOException {
    return Files.readAllLines(queries);
  }
}
