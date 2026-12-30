package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceSessions;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.Login;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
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
    this.spacePath = "/api/chat-spaces/" + space;
  }

  void verify(Long agent, Long folder, Long otherSpace, Long foreignGroup) {
    assertAll(
        () -> discover(cli.environment(), agent),
        () -> createAndMoveGroup(otherSpace, foreignGroup),
        () -> assertForeignFolderIsNotVisible(otherSpace, foreignGroup),
        () -> sessionFlow(agent, folder.toString()),
        () -> readWebFixtures(agent, folder.toString()));
  }

  void verifySharedWrites(Long agent, CliBusinessWorkflow member, Long memberAgent)
      throws Exception {
    assertEquals(actor.user().id().toString(), cli.ok("user", "show").at("/user/id").asString());
    assertEquals(
        member.actor.user().id().toString(),
        member.cli.ok("user", "show").at("/user/id").asString());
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
        cli.ok("session", "rename", session, "--title", title, "--expect-title", expected)
            .required("sessionId")
            .asString());
    other.rejects(
        "DIRECTORY_CHANGED",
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

  void verifyMemberTrash(Long agent, ChatSpaceSessions sessions, Long ownerId) throws Exception {
    assertEquals(actor.user().id().toString(), cli.ok("user", "show").at("/user/id").asString());
    String session =
        createSession(
                "Member draft",
                "root",
                agent,
                cli.environment(),
                cli.workdir(),
                UUID.randomUUID().toString())
            .required("sessionId")
            .asString();
    assertEquals(session, cli.ok("session", "remove", session).required("sessionId").asString());
    Long sessionId = Long.valueOf(session);
    var trash = sessions.trash(ownerId, space, null, 20);
    assertEquals(
        List.of(sessionId), trash.stream().map(ChatSpaceSessions.TrashItem::sessionId).toList());
    var confirmation = sessions.prepareDelete(ownerId, space, sessionId).confirmation();
    rejects("FORBIDDEN", "trash", "list");
    rejects("FORBIDDEN", "trash", "restore", session, "--to", "root");
    rejects("FORBIDDEN", "trash", "delete", session);
    rejects("FORBIDDEN", "trash", "delete", session, "--confirmation", confirmation.toString());
    assertEquals(trash, sessions.trash(ownerId, space, null, 20));
  }

  private void sessionFlow(Long agent, String group) throws Exception {
    EnvironmentId environment = cli.environment();
    Path workdir = cli.workdir();
    String key = UUID.randomUUID().toString();
    JsonNode created = createSession("Draft session", group, agent, environment, workdir, key);
    assertEquals(created, createSession("Draft session", group, agent, environment, workdir, key));
    rejects(
        "IDEMPOTENCY_KEY_REUSED",
        sessionArgs("Different request", group, agent, environment, workdir, key));
    String session = created.required("sessionId").asString();
    String thread = created.required("threadId").asString();
    JsonNode sessions = get(spacePath + "/tree").required("sessions");
    assertEquals(
        2, sessions.size(), sessions.toString()); // authorization source plus one new session
    JsonNode row = item(sessions, "id", session);
    assertEquals("Draft session", row.required("title").asString());
    assertEquals(group, row.required("groupId").asString());
    assertEquals(actor.user().id().toString(), row.required("createdByUserId").asString());
    assertEquals(environment.toString(), row.required("environmentId").asString());
    assertEquals(List.of(thread), ids(row.required("threads"), "id"));
    assertAll(
        () -> discoverSession(session),
        () -> renameAndMoveSession(session, group),
        () ->
            readThreads(
                cli.threadId().toString(), cli.controlId().toString(), thread, agent, workdir),
        () -> schedule(thread, agent),
        () -> trash(session, thread, group, workdir));
  }

  private void renameAndMoveSession(String session, String group) throws Exception {
    assertEquals(
        session,
        cli.ok(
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
        "session",
        "rename",
        session,
        "--title",
        "Stale title",
        "--expect-title",
        "Draft session");
    assertEquals(
        session,
        cli.ok("session", "move", session, "--to", "root", "--expect-parent", group)
            .required("sessionId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED", "session", "move", session, "--to", group, "--expect-parent", group);
    JsonNode moved = treeItem("sessions", session);
    assertEquals("Review session", moved.required("title").asString());
    assertTrue(moved.path("groupId").isNull() || !moved.has("groupId"), moved.toString());
  }

  private void discoverSession(String session) throws Exception {
    assertEquals(
        List.of(session),
        ids(cli.ok("space", "find", "Draft session", "--in", "topics").required("items"), "id"));
    assertEquals(session, cli.ok("space", "info", session).at("/item/id").asString());
  }

  private void assertForeignFolderIsNotVisible(Long otherSpace, Long foreignGroup)
      throws Exception {
    assertEquals(
        "Other folder",
        item(
                get("/api/chat-spaces/" + otherSpace + "/tree").required("groups"),
                "id",
                foreignGroup.toString())
            .required("name")
            .asString());
    rejects("UNAVAILABLE", "space", "info", foreignGroup.toString());
  }

  // Independently verify CLI reads with Web-written fixtures, not just CLI's own writes.
  private void readWebFixtures(Long agent, String group) throws Exception {
    JsonNode fixture =
        createSession(
            "Web readback",
            group,
            agent,
            cli.environment(),
            cli.workdir(),
            UUID.randomUUID().toString());
    String session = fixture.required("sessionId").asString();
    String thread = fixture.required("threadId").asString();
    String path = spacePath + "/schedules";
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
    send(request(spacePath + "/sessions/" + session + "?expectedGroupId=" + group).DELETE(), 204);
    assertAll(
        () -> {
          assertEquals(saved, item(cli.ok("schedule", "list").required("items"), "id", id));
          assertEquals(saved, cli.ok("schedule", "info", id));
        },
        () -> assertInTrash(session),
        () -> previewTrashDelete(session, thread),
        () -> confirmTrashDelete(session, thread));
  }

  private void discover(EnvironmentId environment, Long agent) throws Exception {
    JsonNode visible = item(get("/api/chat-spaces"), "id", space.toString());
    JsonNode overview = cli.ok("space", "show").required("space");
    assertEquals(visible.required("id"), overview.required("id"));
    assertEquals(visible.required("title"), overview.required("name"));
    assertEquals(
        List.of(agent.toString()), ids(cli.ok("space", "list", "agents").required("items"), "id"));
    JsonNode user = cli.ok("user", "show").required("user");
    assertEquals(actor.user().id().toString(), user.required("id").asString());
    assertEquals(actor.user().username(), user.required("username").asString());
    assertEquals(
        List.of(environment.toString()),
        ids(cli.ok("space", "list", "environments").required("items"), "id"));
    assertEquals(
        List.of(agent.toString()),
        ids(cli.ok("space", "find", "workflow-agent", "--in", "agents").required("items"), "id"));
    assertEquals(
        "workflow-host",
        cli.ok("space", "info", environment.toString()).at("/item/name").asString());
  }

  private void createAndMoveGroup(Long otherSpace, Long foreignGroup) throws Exception {
    String archive =
        cli.ok("group", "create", "--name", "Archive folder").required("groupId").asString();
    String group =
        cli.ok("group", "create", "--name", "Draft folder").required("groupId").asString();
    assertEquals(
        group,
        cli.ok("group", "rename", group, "--name", "Review folder", "--expect-name", "Draft folder")
            .required("groupId")
            .asString());
    rejects(
        "DIRECTORY_CHANGED",
        "group",
        "rename",
        group,
        "--name",
        "Stale folder",
        "--expect-name",
        "Draft folder");
    assertEquals(
        group,
        cli.ok("group", "move", group, "--to", archive, "--expect-parent", "root")
            .required("groupId")
            .asString());
    rejects("DIRECTORY_CHANGED", "group", "move", group, "--to", "root", "--expect-parent", "root");
    // The Web user owns both spaces; the shell still cannot use the other space's folder.
    rejects(
        "FORBIDDEN",
        "group",
        "rename",
        foreignGroup.toString(),
        "--name",
        "Wrong space",
        "--expect-name",
        "Other folder");
    assertEquals(
        "Other folder",
        item(
                get("/api/chat-spaces/" + otherSpace + "/tree").required("groups"),
                "id",
                foreignGroup.toString())
            .required("name")
            .asString());
    JsonNode groups = get(spacePath + "/tree").required("groups");
    JsonNode moved = item(groups, "id", group);
    assertEquals("Review folder", moved.required("name").asString());
    assertEquals(archive, moved.required("parentId").asString());

    rejects("GROUP_NOT_EMPTY", "group", "remove", archive);
    assertEquals(groups, get(spacePath + "/tree").required("groups"));

    assertEquals(group, cli.ok("group", "remove", group).required("groupId").asString());
    JsonNode remaining = get(spacePath + "/tree").required("groups");
    assertFalse(ids(remaining, "id").contains(group));
    assertEquals("Archive folder", item(remaining, "id", archive).required("name").asString());
  }

  private JsonNode createSession(
      String title, String group, Long agent, EnvironmentId env, Path cwd, String key)
      throws Exception {
    return cli.ok(sessionArgs(title, group, agent, env, cwd, key));
  }

  private static String[] sessionArgs(
      String title, String group, Long agent, EnvironmentId env, Path cwd, String key) {
    return new String[] {
      "session",
      "create",
      "--title",
      title,
      "--parent",
      group,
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
    JsonNode status = cli.ok("thread", "status");
    assertEquals(source, status.required("threadId").asString());
    assertEquals(control, status.required("activeControlId").asString());
    assertEquals(actor.user().id().toString(), sourceWeb.required("currentActorId").asString());
    assertEquals(sourceWeb.at("/thread/headEntryId"), status.required("headEntryId"));
    assertEquals(sourceWeb.at("/thread/status"), status.required("status"));
    JsonNode history = cli.ok("thread", "history", "--detail").required("items");
    JsonNode match = cli.ok("thread", "search", "hello").required("items");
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
    JsonNode settings = cli.ok("thread", "settings", thread);
    assertEquals(thread, settings.required("threadId").asString());
    assertEquals(web.at("/thread/branchSettings"), settings.required("branchSettings"));
    assertEquals(
        "workflow-agent",
        item(settings.required("agents"), "id", agent.toString()).required("name").asString());
    JsonNode workspace = cli.ok("workspace", "inspect", thread);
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
    assertEquals(space.toString(), created.required("chatSpaceId").asString());
    assertEquals(actor.user().id().toString(), created.required("ownerUserId").asString());
    assertEquals(thread, created.at("/target/threadId").asString());
    assertFalse(created.required("enabled").asBoolean());
    assertEquals(List.of(id), ids(cli.ok("schedule", "list").required("items"), "id"));
    assertEquals(created, cli.ok("schedule", "info", id));
    assertScheduleInWeb(created);
    JsonNode edited =
        cli.ok(
            "schedule",
            "modify",
            id,
            "--expect-version",
            version(created),
            "--title",
            "Updated reminder");
    assertEquals("Updated reminder", edited.required("title").asString());
    rejects("VERSION_CONFLICT", "schedule", "enable", id, "--expect-version", version(created));
    assertScheduleInWeb(edited);
    JsonNode enabled = cli.ok("schedule", "enable", id, "--expect-version", version(edited));
    assertTrue(enabled.required("enabled").asBoolean());
    assertFalse(enabled.required("nextDueAt").asString().isBlank());
    assertScheduleInWeb(enabled);
    JsonNode disabled = cli.ok("schedule", "disable", id, "--expect-version", version(enabled));
    assertFalse(disabled.required("enabled").asBoolean());
    assertTrue(disabled.path("nextDueAt").isNull() || !disabled.has("nextDueAt"));
    assertScheduleInWeb(disabled);
    assertEquals(
        id,
        cli.ok("schedule", "remove", id, "--expect-version", version(disabled))
            .required("id")
            .asString());
    assertEquals(List.of(), ids(get(spacePath + "/schedules"), "id"));
  }

  private void trash(String session, String thread, String group, Path workdir) throws Exception {
    Path file = Files.writeString(workdir.resolve("keep.txt"), "Keep host files");
    assertEquals(session, cli.ok("session", "remove", session).required("sessionId").asString());
    assertFalse(ids(get(spacePath + "/tree").required("sessions"), "id").contains(session));
    assertInTrash(session);
    assertEquals(
        session,
        cli.ok("trash", "restore", session, "--to", group).required("sessionId").asString());
    JsonNode restored = treeItem("sessions", session);
    assertEquals(group, restored.required("groupId").asString());
    assertEquals(List.of(thread), ids(restored.required("threads"), "id"));
    assertEquals(List.of(), ids(get(spacePath + "/trash"), "sessionId"));

    assertEquals(session, cli.ok("session", "remove", session).required("sessionId").asString());
    previewTrashDelete(session, thread);
    rejects(
        "TRASH_CONFIRMATION_REQUIRED",
        "trash",
        "delete",
        session,
        "--confirmation",
        UUID.randomUUID().toString());
    assertInTrash(session);
    confirmTrashDelete(session, thread);
    assertEquals("Keep host files", Files.readString(file));
  }

  private void confirmTrashDelete(String session, String thread) throws Exception {
    JsonNode confirmed =
        request(spacePath + "/trash/" + session + "/delete-confirmation", true, 200);
    assertEquals(List.of(session), ids(confirmed.required("sessions"), "id"));
    assertEquals(List.of(thread), ids(confirmed.required("threads"), "id"));
    String token = confirmed.required("confirmation").asString();
    assertEquals(
        session,
        cli.ok("trash", "delete", session, "--confirmation", token)
            .required("sessionId")
            .asString());
    assertEquals(List.of(), ids(get(spacePath + "/trash"), "sessionId"));
    request("/api/harness/threads/" + thread, false, 404);
    rejects("FORBIDDEN", "trash", "delete", session, "--confirmation", token);
  }

  private void previewTrashDelete(String session, String thread) throws Exception {
    JsonNode preview = cli.ok("trash", "delete", session);
    assertTrue(preview.required("confirmationRequired").asBoolean());
    assertFalse(preview.has("confirmation"));
    assertEquals(List.of(session), ids(preview.required("sessions"), "id"));
    assertEquals(List.of(thread), ids(preview.required("threads"), "id"));
  }

  private static LocalDate futureDate() {
    return LocalDate.now(ZoneOffset.UTC).plusDays(2);
  }

  private void assertScheduleInWeb(JsonNode expected) throws Exception {
    assertEquals(
        expected, item(get(spacePath + "/schedules"), "id", expected.required("id").asString()));
  }

  private void assertInTrash(String session) throws Exception {
    assertEquals(List.of(session), ids(cli.ok("trash", "list").required("sessions"), "sessionId"));
    assertEquals(List.of(session), ids(get(spacePath + "/trash"), "sessionId"));
  }

  private JsonNode treeItem(String collection, String id) throws Exception {
    return item(get(spacePath + "/tree").required(collection), "id", id);
  }

  private JsonNode get(String path) throws Exception {
    return request(path, false, 200);
  }

  private JsonNode request(String path, boolean post, int status) throws Exception {
    var request = request(path);
    if (post) {
      request.POST(HttpRequest.BodyPublishers.noBody());
    }
    return send(request, status);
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
