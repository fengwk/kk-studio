package fun.fengwk.kkstudio.web.environment;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Builds and provisions the production kk-cli for process-level integration tests. */
public final class DaemonBinary {

  private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(120);
  private static final String REQUIRED_GO_VERSION = "go1.27.4";
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private DaemonBinary() {}

  /** Locates the repository root containing {@code environment/}. */
  public static Path repositoryRoot() {
    Path dir = Path.of("").toAbsolutePath().normalize();
    while (dir != null) {
      if (Files.isDirectory(dir.resolve("environment"))) {
        return dir;
      }
      dir = dir.getParent();
    }
    throw new IllegalStateException("Cannot locate repository root containing environment/");
  }

  public static Path build(Path repositoryRoot, Path output) throws IOException {
    return build(repositoryRoot, output, null);
  }

  public static Path build(Path repositoryRoot, Path output, Path overlay) throws IOException {
    String configured = System.getProperty("go.bin");
    if (configured == null || configured.isBlank()) {
      configured = System.getenv("GO_BIN");
    }
    if (configured == null || configured.isBlank()) {
      configured = "go";
    }
    Path go = Path.of(configured);
    String version = run(go.toString(), "version").trim();
    if (!version.startsWith("go version " + REQUIRED_GO_VERSION + " ")) {
      throw new IllegalStateException(
          "Go " + REQUIRED_GO_VERSION + " is required; found: " + version);
    }
    Files.createDirectories(output.toAbsolutePath().getParent());
    ProcessBuilder builder = new ProcessBuilder(go.toString(), "build");
    if (overlay != null) {
      builder.command().add("-overlay=" + overlay.toAbsolutePath());
    }
    builder.command().addAll(List.of("-o", output.toString(), "./cmd/kk-cli"));
    builder.directory(repositoryRoot.resolve("environment").toFile());
    builder.environment().put("CGO_ENABLED", "0");
    return runBuild(builder, output, COMMAND_TIMEOUT);
  }

  static Path runBuild(ProcessBuilder builder, Path output, Duration timeout) throws IOException {
    Path log = Files.createTempFile(output.toAbsolutePath().getParent(), "go-build-", ".log");
    try (Closeable deleteLog = () -> Files.deleteIfExists(log)) {
      Process process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
      try (Closeable stop =
          () -> {
            if (process.isAlive()) {
              process.destroyForcibly().onExit().orTimeout(5, TimeUnit.SECONDS).join();
            }
          }) {
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
          throw new IllegalStateException("kk-cli build timed out after " + timeout);
        }
        if (process.exitValue() != 0) {
          throw new IllegalStateException("kk-cli build failed: " + Files.readString(log));
        }
        return output;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while building kk-cli", interrupted);
    }
  }

  /** Issues an owner-scoped bind code, then redeems it through Studio's loopback HTTP endpoint. */
  public static BoundCard bind(
      HttpClient client, URI studio, String adminCookie, String environmentId, String version)
      throws IOException, InterruptedException {
    if (!"http".equalsIgnoreCase(studio.getScheme())
        || !"127.0.0.1".equals(studio.getHost())
        || studio.getUserInfo() != null
        || studio.getQuery() != null
        || studio.getFragment() != null) {
      throw new IllegalArgumentException("test binding requires the local Studio HTTP origin");
    }
    URI issueUri = studio.resolve("/api/platform/environments/" + environmentId + "/bind-codes");
    HttpRequest issue =
        HttpRequest.newBuilder(issueUri)
            .timeout(Duration.ofSeconds(15))
            .header("Origin", studio.getScheme() + "://" + studio.getRawAuthority())
            .header("Cookie", adminCookie)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    MAPPER.createObjectNode().put("expectedVersion", version).toString()))
            .build();
    JsonNode codeResponse = sendJson(client, issue, 200);
    String code = codeResponse.path("code").asText();
    if (code.isBlank()) {
      throw new IllegalStateException("Studio did not issue an Environment bind code");
    }

    HttpRequest exchange =
        HttpRequest.newBuilder(studio.resolve("/api/daemon/bind"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    MAPPER
                        .createObjectNode()
                        .put("environmentId", environmentId)
                        .put("bindCode", code)
                        .toString()))
            .build();
    JsonNode response = sendJson(client, exchange, 200);
    String token = response.path("daemonToken").asText();
    String publicKey = response.path("studioPublicKey").asText();
    if (token.isBlank() || publicKey.isBlank()) {
      throw new IllegalStateException("Studio returned an incomplete Environment bind response");
    }
    return new BoundCard(
        studio.getScheme() + "://" + studio.getRawAuthority(),
        environmentId,
        UUID.fromString(response.required("deploymentId").asString()),
        response.path("environmentName").asText(),
        publicKey,
        token);
  }

  public static Path provisionCard(Path cardRoot, BoundCard card) throws IOException {
    Path root = cardRoot.toAbsolutePath().normalize();
    Files.createDirectories(root);
    restrictDirectory(root);
    Path directory = Files.createDirectory(root.resolve(card.selector()));
    restrictDirectory(directory);
    writePrivate(
        directory.resolve("daemon.json"),
        MAPPER.writeValueAsString(
                Map.of(
                    "studioOrigin", card.studioOrigin(),
                    "environmentId", card.environmentId(),
                    "deploymentId", card.deploymentId().toString(),
                    "environmentName", card.environmentName(),
                    "studioPublicKey", card.studioPublicKey()))
            + "\n");
    writePrivate(directory.resolve("daemon.token"), card.token());
    return directory;
  }

  private static JsonNode sendJson(HttpClient client, HttpRequest request, int expectedStatus)
      throws IOException, InterruptedException {
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != expectedStatus) {
      throw new IllegalStateException(
          "Studio bind exchange failed (HTTP " + response.statusCode() + ")");
    }
    return MAPPER.readTree(response.body());
  }

  private static void restrictDirectory(Path path) throws IOException {
    if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    }
  }

  private static void writePrivate(Path path, String content) throws IOException {
    if (Files.getFileStore(path.getParent()).supportsFileAttributeView("posix")) {
      Files.createFile(
          path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } else {
      Files.createFile(path);
    }
    Files.writeString(path, content);
  }

  private static String run(String... command) throws IOException {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = readProcess(process);
    if (process.exitValue() != 0) {
      throw new IllegalStateException(String.join(" ", command) + " failed: " + output);
    }
    return output;
  }

  private static String readProcess(Process process) throws IOException {
    try {
      if (!process.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException("command timed out after " + COMMAND_TIMEOUT);
      }
      return new String(process.getInputStream().readAllBytes());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while running Go command", interrupted);
    }
  }

  public record BoundCard(
      String studioOrigin,
      String environmentId,
      UUID deploymentId,
      String environmentName,
      String studioPublicKey,
      String token) {
    public String selector() {
      return deploymentId + "." + environmentId;
    }

    @Override
    public String toString() {
      return "BoundCard[studioOrigin="
          + studioOrigin
          + ", environmentId="
          + environmentId
          + ", environmentName="
          + environmentName
          + ", studioPublicKey="
          + studioPublicKey
          + ", token=[redacted]]";
    }
  }
}
