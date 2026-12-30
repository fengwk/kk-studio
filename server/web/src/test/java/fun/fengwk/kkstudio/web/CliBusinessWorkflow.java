package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.Login;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.web.EnvironmentExecProcessIntegrationTest.LiveCommand;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Business assertions for a single live shell authorization; Web observations use the same user.
 */
final class CliBusinessWorkflow {
  private final HttpClient http = HttpClient.newHttpClient();
  private final RealExecutionCli cli;
  private final Login actor;
  private final String spacePath;
  private final Long space;

  CliBusinessWorkflow(RealExecutionCli cli, Login actor, Long space) {
    this.cli = cli;
    this.actor = actor;
    this.space = space;
    this.spacePath = "/api/spaces/" + space;
  }

  void verify(Long agent, Long folder, Long otherSpace, Long foreignFolder) {
    assertAll(
        () -> discover(cli.environment(), agent),
        () -> createAndMoveFolder(otherSpace, foreignFolder),
        () -> assertForeignFolderIsNotVisible(otherSpace, foreignFolder),
        () -> sessionFlow(agent, folder.toString()),
        () -> readWebFixtures(agent, folder.toString()));
  }

  void verifySharedWrites(Long agent, CliBusinessWorkflow member, Long memberAgent)
      throws Exception {
    assertEquals(
        actor.user().id().toString(), cli.ok("user", "profile", "show").at("/user/id").asString());
    assertEquals(
        member.actor.user().id().toString(),
        member.cli.ok("user", "profile", "show").at("/user/id").asString());
    String key = UUID.randomUUID().toString();
    String[] ownerRequest = draftArgs("Owner draft", agent, key);
    String[] memberRequest = member.draftArgs("Member draft", memberAgent, key);
    JsonNode first = cli.ok(ownerRequest);
    JsonNode second = member.cli.ok(memberRequest);
    String session = first.required("sessionId").asString();
    assertNotEquals(session, second.required("sessionId").asString());
    assertNotEquals(first.required("threadId").asString(), second.required("threadId").asString());
    rejects("IDEMPOTENCY_KEY_REUSED", draftArgs("Changed draft", agent, key));
    member.rejects("IDEMPOTENCY_KEY_REUSED", member.draftArgs("Changed draft", memberAgent, key));
    assertEquals(first, cli.ok(ownerRequest));
    assertEquals(second, member.cli.ok(memberRequest));

    for (var reader : List.of(this, member)) {
      JsonNode sessions = reader.get(spacePath + "/tree").required("sessions");
      assertEquals(4, sessions.size());
      item(sessions, "id", cli.sessionId().toString());
      item(sessions, "id", member.cli.sessionId().toString());
      assertDraft(sessions, first, "Owner draft");
      member.assertDraft(sessions, second, "Member draft");
    }

    renameBefore(member, session, "Owner draft", "Owner review");
    member.renameBefore(this, session, "Owner review", "Member review");
  }

  private String[] draftArgs(String title, Long agent, String key) {
    return sessionArgs(title, "root", agent, cli.environment(), cli.workdir(), key);
  }

  private void assertDraft(JsonNode sessions, JsonNode receipt, String title) {
    JsonNode row = item(sessions, "id", receipt.required("sessionId").asString());
    assertEquals(title, row.required("title").asString());
    assertEquals(actor.user().id().toString(), row.required("createdByUserId").asString());
    assertEquals(cli.environment().toString(), row.required("environmentId").asString());
    assertEquals(
        List.of(receipt.required("threadId").asString()), ids(row.required("threads"), "id"));
  }

  private void renameBefore(
      CliBusinessWorkflow other, String session, String expected, String title) throws Exception {
    assertEquals(
        session,
        cli.ok("space", "session", "rename", session, "--title", title, "--expect-title", expected)
            .required("sessionId")
            .asString());
    other.rejects(
        "DIRECTORY_CHANGED",
        "space",
        "session",
        "rename",
        session,
        "--title",
        "Stale edit",
        "--expect-title",
        expected);
    for (var reader : List.of(this, other)) {
      assertEquals(title, reader.treeItem("sessions", session).required("title").asString());
    }
  }

  void verifyMemberDeletePreview(Long agent) throws Exception {
    assertEquals(
        actor.user().id().toString(), cli.ok("user", "profile", "show").at("/user/id").asString());
    JsonNode created =
        createSession(
            "Member draft",
            "root",
            agent,
            cli.environment(),
            cli.workdir(),
            UUID.randomUUID().toString());
    verifyDeletePreview(
        created.required("sessionId").asString(), created.required("threadId").asString(), false);
  }

  private void sessionFlow(Long agent, String folder) throws Exception {
    EnvironmentId environment = cli.environment();
    Path workdir = cli.workdir();
    String key = UUID.randomUUID().toString();
    JsonNode created = createSession("Draft session", folder, agent, environment, workdir, key);
    assertEquals(created, createSession("Draft session", folder, agent, environment, workdir, key));
    rejects(
        "IDEMPOTENCY_KEY_REUSED",
        sessionArgs("Different request", folder, agent, environment, workdir, key));
    String session = created.required("sessionId").asString();
    String thread = created.required("threadId").asString();
    JsonNode sessions = get(spacePath + "/tree").required("sessions");
    assertEquals(
        2, sessions.size(), sessions.toString()); // authorization source plus one new session
    JsonNode row = item(sessions, "id", session);
    assertEquals("Draft session", row.required("title").asString());
    assertEquals(folder, row.required("folderId").asString());
    assertEquals(actor.user().id().toString(), row.required("createdByUserId").asString());
    assertEquals(environment.toString(), row.required("environmentId").asString());
    assertEquals(List.of(thread), ids(row.required("threads"), "id"));
    assertAll(
        () -> discoverSession(session, folder),
        () -> renameAndMoveSession(session, folder),
        () ->
            readThreads(
                cli.threadId().toString(), cli.controlId().toString(), thread, agent, workdir),
        () -> schedule(thread, agent),
        () -> verifyDeletePreview(session, thread, true));
  }

  private void renameAndMoveSession(String session, String folder) throws Exception {
    assertEquals(
        session,
        cli.ok(
                "space",
                "session",
                "rename",
                session,
                "--title",
                "Review session",
                "--expect-title",
                "Draft session")
            .required("sessionId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED",
        "space",
        "session",
        "rename",
        session,
        "--title",
        "Stale title",
        "--expect-title",
        "Draft session");
    assertEquals(
        session,
        cli.ok("space", "session", "move", session, "--to", "root", "--expect-parent", folder)
            .required("sessionId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED",
        "space",
        "session",
        "move",
        session,
        "--to",
        folder,
        "--expect-parent",
        folder);
    JsonNode moved = treeItem("sessions", session);
    assertEquals("Review session", moved.required("title").asString());
    assertTrue(moved.path("folderId").isNull() || !moved.has("folderId"), moved.toString());
  }

  private void discoverSession(String session, String folder) throws Exception {
    assertEquals(
        List.of(session), ids(cli.ok("space", "tree", "list", folder).required("items"), "id"));
    assertEquals(session, cli.ok("space", "session", "show", session).at("/item/id").asString());
  }

  private void assertForeignFolderIsNotVisible(Long otherSpace, Long foreignFolder)
      throws Exception {
    assertEquals(
        "Other folder",
        item(
                get("/api/spaces/" + otherSpace + "/tree").required("folders"),
                "id",
                foreignFolder.toString())
            .required("name")
            .asString());
    rejects("UNAVAILABLE", "space", "folder", "show", foreignFolder.toString());
  }

  // Independently verify CLI reads with Web-written fixtures, not just CLI's own writes.
  private void readWebFixtures(Long agent, String folder) throws Exception {
    JsonNode fixture =
        createSession(
            "Web readback",
            folder,
            agent,
            cli.environment(),
            cli.workdir(),
            UUID.randomUUID().toString());
    String session = fixture.required("sessionId").asString();
    String thread = fixture.required("threadId").asString();
    String path = "/api/schedules";
    String body =
        """
        {"title":"Web reminder","message":"Read back through CLI","enabled":false,
         "trigger":{"type":"ONCE","localDate":"%s","time":"12:00"},"timeZone":"UTC",
         "agentId":"%s","target":{"type":"CONTINUE","threadId":"%s"}}
        """
            .formatted(futureDate(), agent, cli.threadId());
    JsonNode saved =
        send(
            request(path)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(body)),
            200);
    String id = saved.required("id").asString();
    assertAll(
        () -> {
          assertEquals(saved, item(cli.ok("user", "schedule", "list").required("items"), "id", id));
          assertEquals(saved, cli.ok("user", "schedule", "show", id));
        },
        () -> verifyDeletePreview(session, thread, true));
  }

  private void discover(EnvironmentId environment, Long agent) throws Exception {
    JsonNode visible = item(get("/api/spaces"), "id", space.toString());
    JsonNode overview = cli.ok("space", "profile", "show").required("space");
    assertEquals(visible.required("id"), overview.required("id"));
    assertEquals(visible.required("title"), overview.required("name"));
    var agents = cli.ok("thread", "agent", "list");
    assertEquals("THREAD_BUSY", agents.required("selectionUnavailableReason").asString());
    assertEquals(List.of(), ids(agents.required("items"), "id"));
    JsonNode user = cli.ok("user", "profile", "show").required("user");
    assertEquals(actor.user().id().toString(), user.required("id").asString());
    assertEquals(actor.user().username(), user.required("username").asString());
    assertEquals(
        List.of(environment.toString()),
        ids(cli.ok("environment", "list").required("items"), "id"));
    assertEquals(
        agent.toString(), cli.ok("thread", "agent", "show").required("agentId").asString());
    assertEquals(
        "workflow-host",
        cli.ok("environment", "show", environment.toString()).required("name").asString());
  }

  private void createAndMoveFolder(Long otherSpace, Long foreignFolder) throws Exception {
    String archive =
        cli.ok("space", "folder", "create", "--name", "Archive folder")
            .required("folderId")
            .asString();
    String folder =
        cli.ok("space", "folder", "create", "--name", "Draft folder")
            .required("folderId")
            .asString();
    assertEquals(
        folder,
        cli.ok(
                "space",
                "folder",
                "rename",
                folder,
                "--name",
                "Review folder",
                "--expect-name",
                "Draft folder")
            .required("folderId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED",
        "space",
        "folder",
        "rename",
        folder,
        "--name",
        "Stale folder",
        "--expect-name",
        "Draft folder");
    assertEquals(
        folder,
        cli.ok("space", "folder", "move", folder, "--to", archive, "--expect-parent", "root")
            .required("folderId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED",
        "space",
        "folder",
        "move",
        folder,
        "--to",
        "root",
        "--expect-parent",
        "root");
    // The Web user owns both spaces; the shell still cannot use the other space's folder.
    rejects(
        "FORBIDDEN",
        "space",
        "folder",
        "rename",
        foreignFolder.toString(),
        "--name",
        "Wrong space",
        "--expect-name",
        "Other folder");
    assertEquals(
        "Other folder",
        item(
                get("/api/spaces/" + otherSpace + "/tree").required("folders"),
                "id",
                foreignFolder.toString())
            .required("name")
            .asString());
    JsonNode folders = get(spacePath + "/tree").required("folders");
    JsonNode moved = item(folders, "id", folder);
    assertEquals("Review folder", moved.required("name").asString());
    assertEquals(archive, moved.required("parentId").asString());

    rejects("FOLDER_NOT_EMPTY", "space", "folder", "delete", archive);
    assertEquals(folders, get(spacePath + "/tree").required("folders"));

    assertEquals(
        folder,
        ((LiveCommand) cli.command())
            .approved(
                preview -> {
                  assertEquals(folders, get(spacePath + "/tree").required("folders"));
                  return confirm(preview, "folder.remove", folder, "Review folder");
                },
                "space",
                "folder",
                "delete",
                folder)
            .required("folderId")
            .asString());
    JsonNode remaining = get(spacePath + "/tree").required("folders");
    assertFalse(ids(remaining, "id").contains(folder));
    assertEquals("Archive folder", item(remaining, "id", archive).required("name").asString());
  }

  private JsonNode createSession(
      String title, String folder, Long agent, EnvironmentId env, Path cwd, String key)
      throws Exception {
    return cli.ok(sessionArgs(title, folder, agent, env, cwd, key));
  }

  private static String[] sessionArgs(
      String title, String folder, Long agent, EnvironmentId env, Path cwd, String key) {
    return new String[] {
      "space",
      "session",
      "create",
      "--title",
      title,
      "--parent",
      folder,
      "--agent",
      agent.toString(),
      "--environment",
      env.toString(),
      "--workspace-mode",
      "EXISTING",
      "--cwd",
      cwd.toString(),
      "--key",
      key
    };
  }

  private void readThreads(String source, String control, String thread, Long agent, Path workdir)
      throws Exception {
    JsonNode sourceWeb = get("/api/harness/threads/" + source);
    JsonNode status = cli.ok("thread", "execution", "show");
    assertEquals(
        status.required("headEntryId"), cli.ok("thread", "branch", "show").required("headEntryId"));
    assertEquals(source, status.required("threadId").asString());
    assertEquals(control, status.required("activeControlId").asString());
    assertEquals(actor.user().id().toString(), sourceWeb.required("currentActorId").asString());
    assertEquals(sourceWeb.at("/thread/headEntryId"), status.required("headEntryId"));
    assertEquals(sourceWeb.at("/thread/status"), status.required("status"));
    JsonNode history = cli.ok("thread", "history", "list", "--detail").required("items");
    JsonNode match = cli.ok("thread", "history", "search", "hello").required("items");
    assertEquals(1, match.size());
    JsonNode message = match.get(0);
    assertEquals(source, message.required("threadId").asString());
    assertEquals("hello", message.required("text").asString());
    String entry = message.required("entryId").asString();
    assertEquals("hello", item(history, "entryId", entry).required("text").asString());
    assertEquals(
        "hello",
        item(sourceWeb.required("entries"), "entryId", entry)
            .at("/payload/message/contents/0/text")
            .asString());

    JsonNode web = get("/api/harness/threads/" + thread);
    assertEquals("IDLE", web.at("/thread/status").asString());
    assertEquals(0, web.required("queuedCommands").size());
    JsonNode settings = cli.ok("thread", "agent", "show", thread);
    assertEquals(thread, settings.required("threadId").asString());
    assertEquals(web.at("/thread/branchSettings/agentId"), settings.required("agentId"));
    assertEquals("workflow-agent", settings.required("agentName").asString());
    assertEquals(
        "workflow-agent",
        item(cli.ok("thread", "agent", "list", thread).required("items"), "id", agent.toString())
            .required("name")
            .asString());
    JsonNode workspace = cli.ok("thread", "workspace", "show", thread);
    assertEquals(get(spacePath + "/threads/" + thread + "/workspace"), workspace);
    assertEquals(workdir.toString(), workspace.required("cwd").asString());
    assertEquals("EXISTING", workspace.required("mode").asString());
  }

  private void schedule(String thread, Long agent) throws Exception {
    // A future one-shot alarm verifies enablement without ever dispatching a model call.
    String trigger =
        """
        {"type":"ONCE","localDate":"%s","time":"12:00"}
        """
            .formatted(futureDate())
            .strip();
    JsonNode created =
        cli.ok(
            "user",
            "schedule",
            "create",
            "--title",
            "Review reminder",
            "--message",
            "Review the draft",
            "--enabled",
            "false",
            "--trigger",
            trigger,
            "--time-zone",
            "UTC",
            "--agent",
            agent.toString(),
            "--target",
            "CONTINUE",
            "--thread",
            thread);
    String id = created.required("id").asString();
    assertEquals(space.toString(), created.required("spaceId").asString());
    assertEquals(actor.user().id().toString(), created.required("ownerUserId").asString());
    assertEquals(thread, created.at("/target/threadId").asString());
    assertFalse(created.required("enabled").asBoolean());
    assertEquals(List.of(id), ids(cli.ok("user", "schedule", "list").required("items"), "id"));
    assertEquals(created, cli.ok("user", "schedule", "show", id));
    assertScheduleInWeb(created);
    JsonNode edited =
        cli.ok(
            "user",
            "schedule",
            "edit",
            id,
            "--expect-version",
            version(created),
            "--title",
            "Updated reminder");
    assertEquals("Updated reminder", edited.required("title").asString());
    rejects(
        "VERSION_CONFLICT", "user", "schedule", "enable", id, "--expect-version", version(created));
    assertScheduleInWeb(edited);
    JsonNode enabled =
        cli.ok("user", "schedule", "enable", id, "--expect-version", version(edited));
    assertTrue(enabled.required("enabled").asBoolean());
    assertFalse(enabled.required("nextDueAt").asString().isBlank());
    assertScheduleInWeb(enabled);
    JsonNode disabled =
        cli.ok("user", "schedule", "disable", id, "--expect-version", version(enabled));
    assertFalse(disabled.required("enabled").asBoolean());
    assertTrue(disabled.path("nextDueAt").isNull() || !disabled.has("nextDueAt"));
    assertScheduleInWeb(disabled);
    assertEquals(
        id,
        ((LiveCommand) cli.command())
            .approved(
                preview -> {
                  assertScheduleInWeb(disabled);
                  return confirm(preview, "schedule.remove", id, "Updated reminder");
                },
                "user",
                "schedule",
                "delete",
                id,
                "--expect-version",
                version(disabled))
            .required("id")
            .asString());
    assertEquals(List.of(), ids(get("/api/schedules"), "id"));
  }

  private void verifyDeletePreview(String session, String thread, boolean owner) throws Exception {
    Path file = Files.writeString(cli.workdir().resolve("keep.txt"), "Keep host files");
    JsonNode before = treeItem("sessions", session);
    if (owner) {
      JsonNode preview = cli.ok("thread", "branch", "delete", thread);
      assertTrue(preview.required("confirmationRequired").asBoolean());
      assertFalse(preview.has("confirmation"));
      assertEquals(3, preview.size());
      UUID request = UUID.fromString(preview.required("requestId").asString());
      assertEquals("/confirm-cli/" + request, preview.required("confirmationPath").asString());
      rejects(
          "FORBIDDEN", "thread", "branch", "delete", thread, "--confirmation", request.toString());
    } else {
      rejects("FORBIDDEN", "thread", "branch", "delete", thread);
    }
    var rejected =
        cli.run(
            "thread", "branch", "delete", thread, "--confirmation", UUID.randomUUID().toString());
    assertTrue(rejected.error());
    rejected.assertCapabilityFailure();
    assertEquals(before, treeItem("sessions", session));
    assertEquals("Keep host files", Files.readString(file));
  }

  private String confirm(JsonNode preview, String operation, String id, String name)
      throws Exception {
    assertTrue(preview.required("confirmationRequired").asBoolean());
    assertFalse(preview.has("confirmation"));
    UUID requestId = UUID.fromString(preview.required("requestId").asString());
    assertEquals("/confirm-cli/" + requestId, preview.required("confirmationPath").asString());
    String path = "/api/me/cli-confirmations/" + requestId;
    var action = get(path);
    assertEquals(operation, action.required("operation").asString());
    assertEquals(id, action.required("targetId").asString());
    assertEquals(name, action.required("name").asString());
    return send(
            request(path)
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        cli.json().writeValueAsString(Map.of("name", name)))),
            200)
        .required("confirmation")
        .asString();
  }

  private static LocalDate futureDate() {
    return LocalDate.now(ZoneOffset.UTC).plusDays(2);
  }

  private void assertScheduleInWeb(JsonNode expected) throws Exception {
    assertEquals(expected, item(get("/api/schedules"), "id", expected.required("id").asString()));
  }

  private JsonNode treeItem(String collection, String id) throws Exception {
    return item(get(spacePath + "/tree").required(collection), "id", id);
  }

  private JsonNode get(String path) throws Exception {
    return send(request(path), 200);
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(cli.studio().resolve(path))
        .timeout(Duration.ofSeconds(15))
        .header("Origin", cli.studio().toString())
        .header("Cookie", StudioBrowserSession.COOKIE + "=" + actor.token());
  }

  private JsonNode send(HttpRequest.Builder request, int status) throws Exception {
    var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), response.uri().toString());
    return cli.json().readTree(response.body());
  }

  private void rejects(String code, String... args) throws Exception {
    var outcome = cli.run(args);
    assertTrue(outcome.error(), () -> args[0] + " " + args[1] + " unexpectedly succeeded");
    outcome.assertCapabilityFailure();
    JsonNode error = cli.json().readTree(outcome.text().lines().findFirst().orElseThrow());
    assertEquals(code, error.required("code").asString(), error.toString());
    assertEquals("NOT_STARTED", error.required("outcome").asString());
  }

  private static String version(JsonNode row) {
    return Long.toString(row.required("version").asLong());
  }

  private static List<String> ids(JsonNode array, String field) {
    assertTrue(array.isArray(), array.toString());
    return array.valueStream().map(row -> row.required(field).asString()).toList();
  }

  private static JsonNode item(JsonNode array, String field, String id) {
    return array
        .valueStream()
        .filter(row -> id.equals(row.required(field).asString()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Missing " + field + " " + id + " in " + array));
  }
}
