package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Cross-space Fork HTTP contract against the real PostgreSQL-backed runtime and storage refs. */
class ChatSpaceForkHttpPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String CWD = "/target/workspace";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private SpaceAccess access;
  @Autowired private SessionBlobAccess blobAccess;

  @MockitoBean private SessionDirectoryProbe directoryProbe;

  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID actorId;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    actorId = accounts.create("fork-http-actor", "password-123", StudioRole.USER).id();
    actorCookie = cookie(accounts.login("fork-http-actor", "password-123").token());
  }

  @Test
  void concurrentIdenticalForksCreateOneSessionAndRetainBlobOnce() throws Exception {
    UUID targetSpace = createSpace("Fork target");
    UUID targetEnvironment = environment(actorId, "target-env");
    UUID sourceSession = UUID.randomUUID();
    UUID sourceThread = UUID.randomUUID();
    UUID blob = UUID.randomUUID();
    UUID turnEnd =
        seedSource(
            createSpace("Fork source"),
            environment(actorId, "source-env"),
            sourceSession,
            sourceThread,
            blob,
            UUID.randomUUID());
    UUID key = UUID.randomUUID();
    String body = forkBody(sourceSession, sourceThread, turnEnd, targetEnvironment);

    // Both requests must miss the receipt before either can start the write transaction.
    var probes = new CyclicBarrier(2);
    var stamp = new HostStamp(EnvironmentId.of(targetEnvironment), UUID.randomUUID());
    when(directoryProbe.requireDirectory(targetEnvironment, CWD))
        .thenAnswer(
            invocation -> {
              probes.await(10, TimeUnit.SECONDS);
              return stamp;
            });
    JsonNode created;
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> fork(targetSpace, key, body));
      var second = executor.submit(() -> fork(targetSpace, key, body));
      created = first.get(20, TimeUnit.SECONDS);
      assertEquals(created, second.get(20, TimeUnit.SECONDS));
    }
    verify(directoryProbe, times(2)).requireDirectory(targetEnvironment, CWD);
    verify(directoryProbe).requireCurrent(stamp);
    requestFork(targetSpace, key, body.replace("Forked history", "Different title"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_REUSED"));

    UUID session = UUID.fromString(created.get("sessionId").asText());
    UUID thread = UUID.fromString(created.get("threadId").asText());
    assertEquals("1", created.get("treeVersion").asText());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select tree_version from chat_space where id = ?", Long.class, targetSpace));
    assertEquals(
        List.of(session),
        jdbc.queryForList(
            "select session_id from chat_space_session where space_id = ?",
            UUID.class,
            targetSpace));
    assertEquals(
        List.of(thread),
        jdbc.queryForList(
            "select id from harness_thread where session_id = ?", UUID.class, session));
    assertEquals(
        List.of(session),
        jdbc.queryForList(
            "select session_id from session_blob_ref where blob_id = ? and session_id <> ?",
            UUID.class,
            blob,
            sourceSession));
    assertEquals(2L, blobAccess.requireSpaceActiveBlob(actorId, sourceSession, blob).getRefCount());
  }

  private static String forkBody(
      UUID sourceSession, UUID sourceThread, UUID turnEnd, UUID targetEnvironment) {
    return """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Forked history","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s"}
        """
        .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD);
  }

  @Test
  void forksClosedHistoryAcrossSpacesAndReplaysAtomically() throws Exception {
    UUID sourceSpace = createSpace("Fork source");
    UUID targetSpace = createSpace("Fork target");
    UUID other = accounts.create("fork-http-other", "password-123", StudioRole.USER).id();
    UUID sourceEnvironment = environment(other, "source-env");
    UUID targetEnvironment = environment(actorId, "target-env");
    UUID sourceSession = UUID.randomUUID();
    UUID sourceThread = UUID.randomUUID();
    UUID blob = UUID.randomUUID();
    UUID tempReceipt = UUID.randomUUID();
    UUID turnEnd =
        seedSource(sourceSpace, sourceEnvironment, sourceSession, sourceThread, blob, tempReceipt);

    assertTrue(access.isMember(actorId, sourceSpace));
    assertTrue(access.isMember(actorId, targetSpace));
    assertTrue(access.canUseEnv(actorId, targetEnvironment, targetSpace));

    UUID key = UUID.randomUUID();
    var cwdStamp = new HostStamp(EnvironmentId.of(targetEnvironment), UUID.randomUUID());
    when(directoryProbe.requireDirectory(targetEnvironment, CWD)).thenReturn(cwdStamp);
    String body = forkBody(sourceSession, sourceThread, turnEnd, targetEnvironment);
    // Source Environment access is not required for reading or copying the product history.
    requestFork(
            targetSpace,
            UUID.randomUUID(),
            body.replace(targetEnvironment.toString(), sourceEnvironment.toString()))
        .andExpect(status().isNotFound());
    JsonNode created = fork(targetSpace, key, body);
    JsonNode replay = fork(targetSpace, key, body);

    assertEquals(created, replay);
    UUID forkSession = UUID.fromString(created.get("sessionId").asText());
    UUID forkThread = UUID.fromString(created.get("threadId").asText());
    assertEquals("1", created.get("treeVersion").asText());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ? and session_id = ?",
            Integer.class,
            targetSpace,
            forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ? and environment_id = ? and cwd = ? and session_id = ? and group_id is null and position = 0",
            Integer.class,
            targetSpace,
            targetEnvironment,
            CWD,
            forkSession));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select tree_version from chat_space where id = ?", Long.class, targetSpace));

    assertEquals(
        "Forked history",
        jdbc.queryForObject(
            "select title from harness_session where id = ?", String.class, forkSession));
    assertEquals(
        4,
        jdbc.queryForObject(
            "select count(*) from harness_entry where session_id = ?", Integer.class, forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread where id = ? and session_id = ? and yolo_enabled_by_user_id is null",
            Integer.class,
            forkThread,
            forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Integer.class,
            forkSession,
            blob));
    assertEquals(
        2,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?", Integer.class, blob));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from temp_upload_archive where session_id = ?",
            Integer.class,
            forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from temp_upload_archive where session_id = ? and temp_upload_id = ?",
            Integer.class,
            sourceSession,
            tempReceipt));

    // The first request checks the host route; replay returns its receipt without probing again.
    verify(directoryProbe).requireDirectory(targetEnvironment, CWD);
    verify(directoryProbe).requireCurrent(cwdStamp);

    // Without the source reference, no placement, tree update or retain survives the failed Fork.
    jdbc.update(
        "delete from session_blob_ref where session_id = ? and blob_id = ?", sourceSession, blob);
    requestFork(targetSpace, UUID.randomUUID(), body).andExpect(status().isNotFound());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select tree_version from chat_space where id = ?", Long.class, targetSpace));
    // Removing the source reference also cascades to its temp archive.
    attachSourceBlob(sourceSession, blob, tempReceipt);
    UUID targetGroup = UUID.randomUUID();
    jdbc.update(
        "insert into chat_space_group (id, space_id, name, position) values (?, ?, 'Subfolder', 0)",
        targetGroup,
        targetSpace);
    String groupedBody =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Grouped fork","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s","groupId":"%s"}
        """
            .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, targetGroup);
    JsonNode grouped = fork(targetSpace, UUID.randomUUID(), groupedBody);
    UUID groupedSession = UUID.fromString(grouped.get("sessionId").asText());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ? and group_id = ? and session_id = ? and position = 0",
            Integer.class,
            targetSpace,
            targetGroup,
            groupedSession));
    String missingGroupBody =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Missing folder","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s","groupId":"%s"}
        """
            .formatted(
                sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, UUID.randomUUID());
    requestFork(targetSpace, UUID.randomUUID(), missingGroupBody).andExpect(status().isNotFound());
    assertEquals(
        2,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ?",
            Integer.class,
            targetSpace));
    assertEquals(
        3,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?", Integer.class, blob));

    String version =
        deleteSession(targetSpace, groupedSession, grouped.get("treeVersion").asText());
    assertEquals(2L, blobAccess.requireSpaceActiveBlob(actorId, sourceSession, blob).getRefCount());
    deleteSession(targetSpace, forkSession, version);
    assertEquals(1L, blobAccess.requireSpaceActiveBlob(actorId, sourceSession, blob).getRefCount());
    assertEquals(
        List.of(sourceSession),
        jdbc.queryForList(
            "select session_id from session_blob_ref where blob_id = ?", UUID.class, blob));
    assertEquals(
        List.of(sourceSession),
        jdbc.queryForList(
            "select session_id from temp_upload_archive where temp_upload_id = ? and blob_id = ?",
            UUID.class,
            tempReceipt,
            blob));
  }

  private String deleteSession(UUID space, UUID session, String version) throws Exception {
    var result =
        mvc.perform(
                delete("/api/chat-spaces/{space}/sessions/{session}", space, session)
                    .cookie(actorCookie)
                    .header("Origin", ORIGIN)
                    .param("expectedTreeVersion", version))
            .andExpect(status().isOk())
            .andReturn();
    return mapper.readTree(result.getResponse().getContentAsString()).get("treeVersion").asText();
  }

  private UUID seedSource(
      UUID sourceSpace,
      UUID sourceEnvironment,
      UUID session,
      UUID thread,
      UUID blob,
      UUID tempReceipt) {
    jdbc.update(
        "insert into harness_session(id, title, created_at) values (?, 'Fork source session', current_timestamp)",
        session);
    jdbc.update(
        "insert into chat_space_session(workspace_mode, space_id, group_id, position, session_id, environment_id, cwd, created_by_user_id) values ('EXISTING',?, null, 0, ?, ?, '/source/workspace', ?)",
        sourceSpace,
        session,
        sourceEnvironment,
        actorId);
    jdbc.update(
        "insert into storage_blob(id, sha256, size_bytes, media_type, ref_count) values (?, ?, 32, 'image/png', 1)",
        blob,
        "a".repeat(64));
    attachSourceBlob(session, blob, tempReceipt);

    BranchSettings settings =
        new BranchSettings(
            UUID.fromString("81093e33-bae6-91ab-4afa-a64599475ac4"),
            BuiltinExecution.of(
                UUID.nameUUIDFromBytes("acceptance-stub".getBytes(StandardCharsets.UTF_8)),
                "default"));
    UUID root = insertEntry(session, null, new RootPayload(settings), 0);
    UUID start =
        insertEntry(
            session, root, new TurnStartPayload(TurnStartReason.INPUT, settings, thread), 1);
    UUID message =
        insertEntry(
            session,
            start,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(ResourceMessageContent.media(blob, "source.png"))),
                null,
                null),
            1);
    UUID end =
        insertEntry(
            session,
            message,
            new TurnEndPayload(
                start, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT, null),
            1);
    jdbc.update(
        "insert into harness_thread(id, session_id, head_entry_id, request_hash, name, root_thread_id, yolo_enabled_by_user_id, kind, max_output_tokens, execution_control, next_command_sequence, version, created_at, updated_at) values (?, ?, ?, ?, 'Source', ?, ?, 'USER', null, 'RUNNABLE', 1, 0, current_timestamp, current_timestamp)",
        thread,
        session,
        end,
        "b".repeat(64),
        thread,
        actorId);
    return end;
  }

  private void attachSourceBlob(UUID session, UUID blob, UUID tempReceipt) {
    jdbc.update("insert into session_blob_ref(session_id, blob_id) values (?, ?)", session, blob);
    jdbc.update(
        "insert into temp_upload_archive(session_id, temp_upload_id, blob_id) values (?, ?, ?)",
        session,
        tempReceipt,
        blob);
  }

  private UUID insertEntry(UUID session, UUID parent, EntryPayload payload, int pathTurnCount) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at) values (?, ?, ?, ?, ?::jsonb, ?, 0, current_timestamp)",
        id,
        session,
        parent,
        payload.type().name(),
        new HistoryEntryPayloadJsonCodec().encode(payload),
        pathTurnCount);
    return id;
  }

  private UUID createSpace(String title) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/chat-spaces")
                    .cookie(actorCookie)
                    .header("Origin", ORIGIN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"title\":\"" + title + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return UUID.fromString(
        mapper.readTree(result.getResponse().getContentAsString()).get("id").asText());
  }

  private UUID environment(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        id,
        owner,
        name + "-" + id.toString().substring(0, 8));
    return id;
  }

  private JsonNode fork(UUID targetSpace, UUID key, String body) throws Exception {
    var result = requestFork(targetSpace, key, body).andExpect(status().isOk()).andReturn();
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private ResultActions requestFork(UUID targetSpace, UUID key, String body) throws Exception {
    return mvc.perform(
        post("/api/chat-spaces/" + targetSpace + "/forks")
            .cookie(actorCookie)
            .header("Origin", ORIGIN)
            .header("Idempotency-Key", key.toString())
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  private static Cookie cookie(String token) {
    return new Cookie("studio_session", token);
  }
}
