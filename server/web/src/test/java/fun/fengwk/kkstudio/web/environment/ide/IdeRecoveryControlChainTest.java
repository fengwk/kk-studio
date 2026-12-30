package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** A new production daemon serves persisted drafts without reopening the crashed IDE view. */
@EnabledIfSystemProperty(
    named = IdeProductionChainSupport.CODE_SERVER_RELEASE_PROPERTY,
    matches = ".*")
@EnabledOnOs({OS.LINUX, OS.MAC})
class IdeRecoveryControlChainTest extends IdeProductionChainSupport {
  private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
  private static final UUID VIEW = UUID.fromString("11111111-1111-4111-8111-111111111111");
  @Autowired private StudioAccountService accounts;
  @Autowired private JdbcTemplate jdbc;
  @TempDir Path root;

  @Test
  void recoversOnlyTheCurrentActorsVersionWhileStillAuthorized() throws Exception {
    String password = UUID.randomUUID().toString();
    long actor = accounts.create("draft-author", password, StudioRole.USER).id();
    String author =
        StudioBrowserSession.COOKIE + "=" + accounts.login("draft-author", password).token();
    JsonNode card =
        postJson(
            "/api/platform/environments", "{\"name\":\"draft-host\",\"daemonConfig\":{}}", 201);
    String id = card.required("id").asText();
    long environment = Long.parseLong(id);
    try (HttpClient client = HttpClient.newHttpClient()) {
      URI origin = URI.create(baseUrl().replace("localhost", "127.0.0.1"));
      var bound =
          DaemonBinary.bind(
              client, origin, adminCookieHeader(), id, card.required("version").asText());
      grant(environment, actor);
      publishSnapshot(bound, actor);
      daemon =
          ProductionDaemonFixture.start(
              DaemonBinary.repositoryRoot(),
              explicitCodeServerRelease(),
              bound,
              root.resolve("logs"),
              root.resolve("snapshot/ide/recovery"));
      awaitReady(id, null, 0);
      var api = new RecoveryApi(client, origin, id);
      var first = api.post(author, list(""), 200);
      assertEquals(64, first.required("entries").size());
      String cursor = first.required("cursor").asText();
      assertEquals(first.required("entries").get(63).required("key").asText(), cursor);
      var second = api.post(author, list(cursor), 200);
      assertEquals("", second.required("cursor").asText());
      assertEquals(1, second.required("entries").size());
      var entry = second.required("entries").get(0);
      assertEquals(VIEW + ".json", entry.required("key").asText());
      assertTrue(entry.required("complete").asBoolean());
      assertEquals(1, entry.required("documents").asInt());
      String version = entry.required("version").asText();
      var read = draft(version, 0, false);
      var delete = draft(version, 0, true);
      String owner = adminCookieHeader();
      assertTrue(api.post(owner, list(""), 200).required("entries").isEmpty());
      api.post(owner, read, 409);
      api.post(owner, delete, 409);
      String stale = UUID.randomUUID().toString();
      api.post(author, draft(stale, 0, false), 409);
      api.post(author, draft(stale, 0, true), 409);
      assertEquals(
          1,
          jdbc.update(
              "delete from environment_share where environment_id=? and user_id=?",
              environment,
              actor));
      api.post(author, list(""), 404);
      api.post(author, read, 404);
      api.post(author, delete, 404);
      grant(environment, actor);

      Path original = root.resolve("workspace/original.txt");
      Path copy = root.resolve("recovered.txt");
      var head = api.post(author, read, 200);
      assertEquals(original.toString(), head.required("path").asText());
      assertTrue(head.required("more").asBoolean());
      byte[] bytes = Base64.getDecoder().decode(head.required("content").asText());
      assertEquals(256 << 10, bytes.length);
      Files.write(copy, bytes, StandardOpenOption.CREATE_NEW);
      var tail = api.post(author, draft(version, bytes.length, false), 200);
      assertFalse(tail.required("more").asBoolean());
      Files.write(
          copy,
          Base64.getDecoder().decode(tail.required("content").asText()),
          StandardOpenOption.APPEND);
      String expected = "a".repeat(bytes.length - 1) + "草稿\r\n";
      assertEquals(expected, Files.readString(copy));
      assertTrue(Files.isRegularFile(daemon.ideRecoveryBackup(VIEW)));
      api.post(author, delete, 200);
      assertTrue(Files.notExists(daemon.ideRecoveryBackup(VIEW)));
      assertTrue(api.post(author, list(cursor), 200).required("entries").isEmpty());
      assertEquals(first, api.post(author, list(""), 200));
      api.post(author, read, 409);
      assertEquals("disk", Files.readString(original));
      assertEquals(expected, Files.readString(copy));
    }
  }

  private void grant(long environment, long actor) {
    assertEquals(
        1,
        jdbc.update(
            "insert into environment_share(environment_id,user_id) values (?,?)",
            environment,
            actor));
  }

  private void publishSnapshot(DaemonBinary.BoundCard card, long actor) throws Exception {
    String go = System.getProperty("go.bin", System.getenv().getOrDefault("GO_BIN", "go"));
    var builder =
        new ProcessBuilder(
                go,
                "test",
                "-p",
                "2",
                "-count=1",
                "-run",
                "^TestRecoveryControlChainSnapshot$",
                "./internal/ide")
            .directory(DaemonBinary.repositoryRoot().resolve("environment").toFile())
            .redirectErrorStream(true)
            .redirectOutput(root.resolve("snapshot.log").toFile());
    builder.environment().put("GOPROXY", "off");
    builder.environment().put("KK_TEST_RECOVERY_ROOT", root.toString());
    builder.environment().put("KK_TEST_ACTOR", Long.toString(actor));
    builder.environment().put("KK_TEST_ENVIRONMENT", card.environmentId());
    builder.environment().put("KK_TEST_DEPLOYMENT", card.deploymentId().toString());
    Process process = builder.start();
    try {
      assertTrue(process.waitFor(120, TimeUnit.SECONDS));
      assertEquals(
          0, process.exitValue(), () -> "snapshot harness failed: " + root.resolve("snapshot.log"));
    } finally {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().onExit().orTimeout(5, TimeUnit.SECONDS).join();
      }
    }
  }

  private static IdeRecoveryRequestDTO list(String cursor) {
    return new IdeRecoveryRequestDTO(cursor, "", "", 0, 0, false);
  }

  private static IdeRecoveryRequestDTO draft(String version, int offset, boolean delete) {
    return new IdeRecoveryRequestDTO("", VIEW + ".json", version, 0, offset, delete);
  }

  private record RecoveryApi(HttpClient client, URI origin, String id) {
    JsonNode post(String cookie, IdeRecoveryRequestDTO query, int status) throws Exception {
      var request =
          HttpRequest.newBuilder(origin.resolve("/api/ide/environments/" + id + "/recovery"))
              .timeout(Duration.ofSeconds(20))
              .header("Cookie", cookie)
              .header("Origin", origin.toString())
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(JSON_MAPPER.writeValueAsString(query)))
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(status, response.statusCode());
      JsonNode body = JSON_MAPPER.readTree(response.body());
      if (status != 200) {
        assertEquals(
            status == 409 ? "IDE_UNAVAILABLE" : "RESOURCE_NOT_FOUND",
            body.required("reason").asText());
        assertFalse(body.has("content"));
        assertFalse(body.has("path"));
      }
      return body;
    }
  }
}
