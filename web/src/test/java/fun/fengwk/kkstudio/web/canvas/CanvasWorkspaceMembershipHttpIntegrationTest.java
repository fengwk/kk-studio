package fun.fengwk.kkstudio.web.canvas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Real PostgreSQL acceptance for Canvas writes under Workspace membership revocation. */
@Import(WebStorageS3TestConfiguration.class)
class CanvasWorkspaceMembershipHttpIntegrationTest extends WebPostgresTestSupport {
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(25);
  private static final long LOCK_WAIT_TIMEOUT_SECONDS = 10;

  @LocalServerPort private int port;
  @Autowired private ObjectMapper mapper;
  @Autowired private StudioAccountService accounts;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StorageUploadService uploadService;
  @Autowired private S3StorageService s3Storage;

  /**
   * The command takes the member lock before waiting on the Canvas document; it wins the race, then
   * removal commits and both fresh and idempotent replays are denied without writes.
   */
  @Test
  @Timeout(value = 40, unit = TimeUnit.SECONDS)
  void canvasMemberLockPrecedesDocumentLockAndRevocationDeniesNewAndRepeatedCommands()
      throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    User member = createUser("canvas-race-member");
    Workspace workspace = createWorkspace(client);
    addMember(client, workspace.id, member.id);
    String canvasId = createCanvas(client, workspace);

    String firstKey = UUID.randomUUID().toString();
    String firstCommand = createTextNodeCommand(firstKey, UUID.randomUUID(), "committed");
    assertStatus(
        send(client, "POST", canvasPath(canvasId) + "/commands", firstCommand, firstKey, member),
        200);
    assertStatus(
        send(client, "POST", canvasPath(canvasId) + "/commands", firstCommand, firstKey, member),
        200);
    assertEquals(1L, canvasRevision(canvasId));
    assertEquals(1, commandCount(canvasId));
    assertEquals(1, nodeCount(canvasId));

    ExecutorService requests = Executors.newFixedThreadPool(2);
    Future<HttpResponse<String>> removal = null;
    Future<HttpResponse<String>> command = null;
    String winningKey = UUID.randomUUID().toString();
    String winningCommand =
        createTextNodeCommand(winningKey, UUID.randomUUID(), "wins-before-revoke");
    String newKey = UUID.randomUUID().toString();
    String newCommand = createTextNodeCommand(newKey, UUID.randomUUID(), "must-not-commit");
    try (Connection blocker =
        DriverManager.getConnection(sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword())) {
      blocker.setAutoCommit(false);
      blocker.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      int blockerPid;
      try (PreparedStatement lockDocument =
          blocker.prepareStatement("select id from canvas_document where id = ? for update")) {
        lockDocument.setObject(1, UUID.fromString(canvasId));
        try (ResultSet result = lockDocument.executeQuery()) {
          assertTrue(result.next());
        }
      }
      try (PreparedStatement pid = blocker.prepareStatement("select pg_backend_pid()")) {
        try (ResultSet result = pid.executeQuery()) {
          result.next();
          blockerPid = result.getInt(1);
        }
      }

      command =
          requests.submit(
              () ->
                  send(
                      client,
                      "POST",
                      canvasPath(canvasId) + "/commands",
                      winningCommand,
                      winningKey,
                      member));
      awaitCanvasCommandBlockedByDocument(blockerPid);

      removal = requests.submit(() -> removeMember(client, workspace.id, member.id));
      awaitRemovalBlockedBehindCanvasCommand(blockerPid);
      blocker.commit();

      HttpResponse<String> commandResponse =
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertStatus(commandResponse, 200);
      HttpResponse<String> removalResponse =
          removal.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertStatus(removalResponse, 204);
    } finally {
      if (removal != null && !removal.isDone()) {
        removal.cancel(true);
      }
      if (command != null && !command.isDone()) {
        command.cancel(true);
      }
      requests.shutdownNow();
      assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
    }

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from workspace_member where workspace_id = ? and user_id = ?",
            Integer.class,
            UUID.fromString(workspace.id),
            member.id));
    assertDeniedCommand(
        send(client, "POST", canvasPath(canvasId) + "/commands", newCommand, newKey, member));
    assertDeniedCommand(
        send(
            client,
            "POST",
            canvasPath(canvasId) + "/commands",
            winningCommand,
            winningKey,
            member));
    assertEquals(2L, canvasRevision(canvasId));
    assertEquals(2, commandCount(canvasId), "rejected requests must not write dedup records");
    assertEquals(2, nodeCount(canvasId), "rejected requests must not create Canvas nodes");
  }

  /**
   * A workspace member cannot consume another member's unconsumed READY upload or move its Blob
   * ref.
   */
  @Test
  void anotherWorkspaceMemberCannotConsumeReadyUpload() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    User uploader = createUser("canvas-upload-owner");
    User otherMember = createUser("canvas-upload-other");
    Workspace workspace = createWorkspace(client);
    addMember(client, workspace.id, uploader.id);
    addMember(client, workspace.id, otherMember.id);
    String canvasId = createCanvas(client, workspace);

    byte[] content = "private canvas upload".getBytes(StandardCharsets.UTF_8);
    String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    StorageUploadReserveRequestDTO reserve = new StorageUploadReserveRequestDTO();
    reserve.setFilename("private.txt");
    reserve.setMediaType("text/plain");
    reserve.setSizeBytes((long) content.length);
    reserve.setSha256(sha256);
    String uploadId = uploadService.reserve(reserve, uploader.id).getId();
    s3Storage.putObject(
        StorageObjectKeys.uploadOriginal(UUID.fromString(uploadId)),
        new ByteArrayInputStream(content),
        content.length,
        "text/plain",
        Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha256)));
    uploadService.complete(UUID.fromString(uploadId), uploader.id);
    UUID blobId =
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ? and owner_user_id = ?",
            UUID.class,
            UUID.fromString(uploadId),
            uploader.id);
    assertEquals(1, blobRefCount(blobId));

    String idempotencyKey = UUID.randomUUID().toString();
    String command = createBlobNodeCommand(idempotencyKey, UUID.randomUUID(), uploadId);
    HttpResponse<String> denied =
        send(
            client,
            "POST",
            canvasPath(canvasId) + "/commands",
            command,
            idempotencyKey,
            otherMember);
    assertEquals(404, denied.statusCode(), denied.body());
    JsonNode problem = mapper.readTree(denied.body());
    assertEquals(DomainErrorCode.NOT_FOUND.code(), problem.path("code").asText());
    assertTrue(problem.path("reason").isMissingNode(), "member reached upload authorization");
    assertEquals(0L, canvasRevision(canvasId));
    assertEquals(0, nodeCount(canvasId));
    assertEquals(0, commandCount(canvasId));
    assertEquals(
        1, blobRefCount(blobId), "rejected consumption must preserve the upload's Blob hold");
    assertEquals(
        uploader.id,
        jdbc.queryForObject(
            "select owner_user_id from storage_upload where id = ?",
            UUID.class,
            UUID.fromString(uploadId)));
    assertEquals(
        blobId,
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ?",
            UUID.class,
            UUID.fromString(uploadId)));
  }

  private User createUser(String username) {
    String password = "canvas-membership-test-password";
    var created = accounts.create(username, password, StudioRole.USER);
    return new User(created.id(), accounts.login(username, password).token());
  }

  private Workspace createWorkspace(HttpClient client) throws Exception {
    JsonNode workspace =
        json(
            send(
                client,
                "POST",
                "/api/admin/workspaces",
                """
                {"title":"Canvas membership","rootFolderName":"Root","defaultAgentName":"default-assistant"}
                """,
                UUID.randomUUID().toString(),
                null));
    String workspaceId = workspace.path("id").asText();
    UUID adminId =
        accounts
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
            .user()
            .id();
    addMember(client, workspaceId, adminId);
    return new Workspace(workspaceId);
  }

  private void addMember(HttpClient client, String workspaceId, UUID userId) throws Exception {
    HttpResponse<String> response =
        send(
            client,
            "PUT",
            "/api/admin/workspaces/" + workspaceId + "/members/" + userId,
            null,
            null,
            null);
    assertStatus(response, 204);
  }

  private HttpResponse<String> removeMember(HttpClient client, String workspaceId, UUID userId)
      throws Exception {
    return send(
        client,
        "DELETE",
        "/api/admin/workspaces/" + workspaceId + "/members/" + userId,
        null,
        null,
        null);
  }

  private String createCanvas(HttpClient client, Workspace workspace) throws Exception {
    JsonNode tree =
        json(send(client, "GET", "/api/workspaces/" + workspace.id + "/tree", null, null, null));
    String folderId = tree.at("/folders/0/id").asText();
    JsonNode canvas =
        json(
            send(
                client,
                "POST",
                "/api/workspaces/" + workspace.id + "/canvases",
                "{\"folderId\":\"%s\",\"title\":\"Canvas\",\"expectedTreeVersion\":\"0\"}"
                    .formatted(folderId),
                UUID.randomUUID().toString(),
                null));
    return canvas.path("id").asText();
  }

  private HttpResponse<String> send(
      HttpClient client, String method, String path, String body, String key, User user)
      throws Exception {
    URI uri = URI.create("http://localhost:" + port + path);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(uri)
            .timeout(REQUEST_TIMEOUT)
            .header(
                "Cookie",
                user == null ? adminCookieHeader() : StudioBrowserSession.COOKIE + "=" + user.token)
            .header("Origin", "http://localhost:" + port);
    if (body != null) {
      request.header("Content-Type", "application/json");
    }
    if (key != null) {
      request.header("Idempotency-Key", key);
    }
    return client.send(
        request
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode json(HttpResponse<String> response) throws Exception {
    assertStatus(response, 200);
    return mapper.readTree(response.body());
  }

  private static void assertStatus(HttpResponse<String> response, int expected) {
    assertEquals(expected, response.statusCode(), response.body());
  }

  private static String canvasPath(String canvasId) {
    return "/api/canvas/canvases/" + canvasId;
  }

  private static String createTextNodeCommand(String key, UUID nodeId, String text) {
    return """
        {"idempotencyKey":"%s","commands":[{"type":"CREATE_NODE","nodeId":"%s","name":"%s","transform":{"x":0,"y":0,"width":10,"height":10},"resources":[{"type":"TEXT","name":"text","textContent":"%s"}]}]}
        """
        .formatted(key, nodeId, text, text);
  }

  private static String createBlobNodeCommand(String key, UUID nodeId, String uploadId) {
    return """
        {"idempotencyKey":"%s","commands":[{"type":"CREATE_NODE","nodeId":"%s","name":"node","transform":{"x":0,"y":0,"width":10,"height":10},"resources":[{"type":"BLOB","name":"upload","uploadId":"%s"}]}]}
        """
        .formatted(key, nodeId, uploadId);
  }

  private long canvasRevision(String canvasId) {
    return jdbc.queryForObject(
        "select revision from canvas_document where id = ?", Long.class, UUID.fromString(canvasId));
  }

  private int nodeCount(String canvasId) {
    return jdbc.queryForObject(
        "select count(*) from canvas_node where canvas_id = ?",
        Integer.class,
        UUID.fromString(canvasId));
  }

  private int commandCount(String canvasId) {
    return jdbc.queryForObject(
        "select count(*) from canvas_command_dedup where canvas_id = ?",
        Integer.class,
        UUID.fromString(canvasId));
  }

  private int blobRefCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Integer.class, blobId);
  }

  private void assertDeniedCommand(HttpResponse<String> response) throws Exception {
    assertEquals(404, response.statusCode(), response.body());
    assertEquals("RESOURCE_NOT_FOUND", mapper.readTree(response.body()).path("reason").asText());
  }

  private void awaitCanvasCommandBlockedByDocument(int blockerPid) throws Exception {
    awaitLockWait(
        """
        select count(*)
        from pg_stat_activity command
        where command.datname = current_database()
          and command.state = 'active'
          and command.wait_event_type = 'Lock'
          and command.query ilike '%canvas_document%for update%'
          and ? = any(pg_blocking_pids(command.pid))
        """,
        blockerPid, "Canvas command did not wait for the locked document");
  }

  private void awaitRemovalBlockedBehindCanvasCommand(int documentBlockerPid) throws Exception {
    awaitLockWait(
        """
        select count(*)
        from pg_stat_activity removal
        where removal.datname = current_database()
          and removal.state = 'active'
          and removal.wait_event_type = 'Lock'
          and removal.query ilike '%delete from workspace_member%'
          and exists (
            select 1
            from pg_stat_activity command
            where command.pid = any(pg_blocking_pids(removal.pid))
              and command.query ilike '%canvas_document%for update%'
              and ? = any(pg_blocking_pids(command.pid))
          )
        """,
        documentBlockerPid,
        "Member removal was not blocked behind the Canvas command's document wait");
  }

  private void awaitLockWait(String sql, int blockerPid, String failureMessage) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCK_WAIT_TIMEOUT_SECONDS);
    try (Connection monitor =
            DriverManager.getConnection(
                sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
        PreparedStatement statement = monitor.prepareStatement(sql)) {
      statement.setInt(1, blockerPid);
      statement.setQueryTimeout((int) LOCK_WAIT_TIMEOUT_SECONDS);
      while (System.nanoTime() < deadline) {
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (result.getInt(1) > 0) {
            return;
          }
        }
        Thread.sleep(25);
      }
    }
    throw new AssertionError(failureMessage);
  }

  private record User(UUID id, String token) {}

  private record Workspace(String id) {}
}
