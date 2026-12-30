package fun.fengwk.kkstudio.web.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Shared shell and Local-turn probes through an execution-authorized kk-cli. */
public final class LspInteropFixture {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String TYPESCRIPT = "typescript-language-server";
  private static final String SOURCE = "price.ts";

  private LspInteropFixture() {}

  @FunctionalInterface
  public interface AuthorizedCli {
    String run(String... args) throws Exception;
  }

  public static Path typeScriptWorkspace(Path workdir) throws IOException {
    Files.writeString(workdir.resolve("tsconfig.json"), "{\"include\":[\"*.ts\"]}");
    return Files.writeString(
        workdir.resolve(SOURCE), "export function price() { return 42; }\nprice();\n");
  }

  public static Path bundleNode(Path distribution, Path node) throws IOException {
    Path runtime = Files.createDirectories(distribution.resolve("runtime/code-server/lib"));
    return Files.copy(
        node.toRealPath(), runtime.resolve("node"), StandardCopyOption.COPY_ATTRIBUTES);
  }

  public static void stageTypeScriptPackage(Path repo, Path files, Path card, Path node)
      throws Exception {
    var builder =
        new ProcessBuilder(
                System.getProperty("go.bin", "go"),
                "test",
                "-count=1",
                "-timeout=5m",
                "-run",
                "^TestStageTypeScriptForLocalTurn$",
                "./internal/lsp",
                "-args",
                "-lsp-local-turn-data-dir",
                card.toString())
            .directory(repo.resolve("environment").toFile())
            .redirectErrorStream(true)
            .redirectOutput(files.resolve("lsp-package.log").toFile());
    builder.environment().put("KK_LSP_TEST_NODE", node.toString());
    Process stage = builder.start();
    try {
      assertTrue(
          stage.waitFor(6, TimeUnit.MINUTES), "managed TypeScript package staging timed out");
      assertEquals(0, stage.exitValue(), "managed TypeScript package staging failed");
    } finally {
      if (stage.isAlive()) {
        stage.destroyForcibly();
      }
    }
  }

  public static void assertManagedTypeScript(Path definition, AuthorizedCli cli) throws Exception {
    assertServerStatus(cli, TYPESCRIPT, "MANAGED");
    assertEquals(
        definition.toRealPath() + ":1:17",
        cli.run("lsp", "goto-definition", SOURCE, "--line", "2").strip());
  }

  public static void assertServerStatus(AuthorizedCli cli, String id, String source)
      throws Exception {
    var server =
        JSON.readTree(cli.run("--json", "lsp", "list"))
            .valueStream()
            .filter(item -> id.equals(item.required("ID").asString()))
            .findFirst()
            .orElseThrow();
    assertEquals(source, server.required("Source").asString());
    assertEquals("AVAILABLE", server.required("Status").asString());
  }

  /** An offline stdio peer for testing exact workspace/document and position forwarding. */
  public static void main(String[] args) throws IOException {
    Path trace = Path.of(args[0]);
    var input = new BufferedInputStream(System.in);
    JsonNode message;
    while ((message = readMessage(input)) != null) {
      String method = message.required("method").asString();
      if (method.equals("exit")) {
        return;
      }
      if (!message.has("id")) {
        continue;
      }
      var response = JSON.createObjectNode().put("jsonrpc", "2.0");
      response.set("id", message.required("id"));
      switch (method) {
        case "initialize" -> response.set(
            "result",
            JSON.valueToTree(
                Map.of("capabilities", Map.of("textDocumentSync", 1, "definitionProvider", true))));
        case "textDocument/definition" -> {
          var params = message.required("params");
          var position = params.required("position");
          Files.writeString(
              trace,
              position.required("line").asInt()
                  + ":"
                  + position.required("character").asInt()
                  + "\n",
              StandardOpenOption.CREATE,
              StandardOpenOption.APPEND);
          response.set(
              "result",
              JSON.valueToTree(
                  Map.of(
                      "uri", params.required("textDocument").required("uri"),
                      "range", Map.of("start", position, "end", position))));
        }
        default -> response.putNull("result");
      }
      byte[] bytes = JSON.writeValueAsBytes(response);
      System.out.write(
          ("Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      System.out.write(bytes);
      System.out.flush();
    }
  }

  private static JsonNode readMessage(BufferedInputStream input) throws IOException {
    var line = new StringBuilder();
    int length = -1;
    for (int next; (next = input.read()) != -1; ) {
      if (next == '\r') {
        continue;
      }
      if (next != '\n') {
        line.append((char) next);
      } else if (line.isEmpty()) {
        if (length < 0) {
          throw new IOException("missing LSP Content-Length");
        }
        return JSON.readTree(input.readNBytes(length));
      } else {
        String header = line.toString();
        if (header.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
          length = Integer.parseInt(header.substring("content-length:".length()).strip());
        }
        line.setLength(0);
      }
    }
    return null;
  }
}
