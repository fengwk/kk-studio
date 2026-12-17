package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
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
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;

import java.util.List;
import java.util.UUID;

/** Cross-space Fork HTTP contract against the real PostgreSQL-backed runtime and storage refs. */
class ChatSpaceForkHttpPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String CWD = "/target/workspace";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceAccess access;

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
    String body =
        "{\"sourceSessionId\":\"%s\",\"sourceThreadId\":\"%s\",\"turnEndEntryId\":\"%s\","
                .formatted(sourceSession, sourceThread, turnEnd)
            + "\"title\":\"Forked history\",\"environmentId\":\"%s\",\"cwd\":\"%s\"}"
                .formatted(targetEnvironment, CWD);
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
            "select count(*) from chat_space_item where chat_space_id = ? and harness_session_id = ?",
            Integer.class,
            targetSpace,
            forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_item where chat_space_id = ? and environment_id = ? and cwd = ? and harness_session_id = ? and group_id is null and position = 0",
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
            "select name from harness_session where id = ?", String.class, forkSession));
    assertEquals(
        4,
        jdbc.queryForObject(
            "select count(*) from harness_entry where session_id = ?", Integer.class, forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread where id = ? and session_id = ? and yolo_enabled_by is null",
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
            "select count(*) from session_temp_archive where session_id = ?",
            Integer.class,
            forkSession));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from session_temp_archive where session_id = ? and receipt_id = ?",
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
    // Re-attach blob reference and verify Fork supports placing into a specific target folder.
    jdbc.update(
        "insert into session_blob_ref (session_id, blob_id) values (?, ?)", sourceSession, blob);
    UUID targetGroup = UUID.randomUUID();
    jdbc.update(
        "insert into chat_space_group (id, chat_space_id, name, position) values (?, ?, 'Subfolder', 0)",
        targetGroup,
        targetSpace);
    String groupedBody =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Grouped fork","environmentId":"%s","cwd":"%s","groupId":"%s"}
        """
            .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, targetGroup);
    JsonNode grouped = fork(targetSpace, UUID.randomUUID(), groupedBody);
    UUID groupedSession = UUID.fromString(grouped.get("sessionId").asText());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_item where chat_space_id = ? and group_id = ? and harness_session_id = ? and position = 0",
            Integer.class,
            targetSpace,
            targetGroup,
            groupedSession));
    String missingGroupBody =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Missing folder","environmentId":"%s","cwd":"%s","groupId":"%s"}
        """
            .formatted(
                sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, UUID.randomUUID());
    requestFork(targetSpace, UUID.randomUUID(), missingGroupBody).andExpect(status().isNotFound());
    assertEquals(
        2,
        jdbc.queryForObject(
            "select count(*) from chat_space_item where chat_space_id = ?",
            Integer.class,
            targetSpace));
    assertEquals(
        3,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?", Integer.class, blob));
  }

  private UUID seedSource(
      UUID sourceSpace,
      UUID sourceEnvironment,
      UUID session,
      UUID thread,
      UUID blob,
      UUID tempReceipt) {
    jdbc.update(
        "insert into harness_session(id, name, created_at) values (?, 'Fork source session', current_timestamp)",
        session);
    jdbc.update(
        "insert into chat_space_item(chat_space_id, group_id, position, harness_session_id, environment_id, cwd, created_by_user_id) values (?, null, 0, ?, ?, '/source/workspace', ?)",
        sourceSpace,
        session,
        sourceEnvironment,
        actorId);
    jdbc.update(
        "insert into storage_blob(id, sha256, size_bytes, media_type, ref_count) values (?, ?, 32, 'image/png', 1)",
        blob,
        "a".repeat(64));
    jdbc.update("insert into session_blob_ref(session_id, blob_id) values (?, ?)", session, blob);
    jdbc.update(
        "insert into session_temp_archive(session_id, receipt_id, blob_id) values (?, ?, ?)",
        session,
        tempReceipt,
        blob);

    BranchSettings settings =
        new BranchSettings(
            "default-assistant",
            BuiltinExecution.of(ModelSelection.model("acceptance-stub", "default")));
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
        "insert into harness_thread(id, session_id, head_entry_id, creation_request_hash, name, root_thread_id, yolo_enabled_by, kind, constraints, execution_control, next_command_sequence, version, created_at, updated_at) values (?, ?, ?, ?, 'Source', ?, ?, 'USER', '{\"maxOutputTokens\":null,\"allowAutoCompaction\":true}'::jsonb, 'RUNNABLE', 1, 0, current_timestamp, current_timestamp)",
        thread,
        session,
        end,
        "b".repeat(64),
        thread,
        actorId);
    return end;
  }

  private UUID insertEntry(UUID session, UUID parent, EntryPayload payload, int pathTurnCount) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into harness_entry(id, session_id, parent_entry_id, entry_type, payload, path_turn_count, path_tool_call_count, created_at) values (?, ?, ?, ?, ?::jsonb, ?, 0, current_timestamp)",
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
        "insert into environment(id, owner_user_id, name, daemon_config) values (?, ?, ?, '{}'::jsonb)",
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
