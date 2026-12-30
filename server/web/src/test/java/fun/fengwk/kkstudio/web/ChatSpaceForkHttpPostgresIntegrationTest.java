package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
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
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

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
  @Autowired private SessionBlobRefManager refs;
  @Autowired private StorageFileGrants grants;
  @Autowired private PlatformTransactionManager transactions;

  @MockitoBean private SessionDirectoryProbe directoryProbe;

  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID fileToken;
  private Long actorId;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    actorId = accounts.create("fork-http-actor", "password-123", StudioRole.USER).id();
    actorCookie = cookie(accounts.login("fork-http-actor", "password-123").token());
  }

  @Test
  void concurrentIdenticalForksCreateOneSessionAndRetainBlobOnce() throws Exception {
    Long targetSpace = createSpace("Fork target");
    Long targetEnvironment = environment(actorId, "target-env");
    Long sourceSession = nextId();
    Long sourceThread = nextId();
    Long blob = nextId();
    Long turnEnd =
        seedSource(
            createSpace("Fork source"),
            environment(actorId, "source-env"),
            sourceSession,
            sourceThread,
            blob,
            nextId(),
            token -> ResourceMessageContent.media(token, "source.png"));
    UUID key = UUID.randomUUID();
    String body = forkBody(sourceSession, sourceThread, turnEnd, targetEnvironment);

    // Hold the first request after reservation, before it can commit the placement and Blob ref.
    var probing = new CountDownLatch(1);
    var releaseProbe = new CountDownLatch(1);
    var stamp = new HostStamp(EnvironmentId.of(targetEnvironment), UUID.randomUUID());
    when(directoryProbe.requireDirectory(targetEnvironment, CWD))
        .thenAnswer(
            invocation -> {
              probing.countDown();
              assertTrue(releaseProbe.await(10, TimeUnit.SECONDS));
              return stamp;
            });
    JsonNode created;
    try (var executor = Executors.newSingleThreadExecutor()) {
      var first = executor.submit(() -> fork(targetSpace, key, body));
      try {
        assertTrue(probing.await(10, TimeUnit.SECONDS));
        requestFork(targetSpace, key, body)
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.reason").value("CREATION_IN_PROGRESS"));
      } finally {
        releaseProbe.countDown();
      }
      created = first.get(20, TimeUnit.SECONDS);
    }
    assertEquals(created, fork(targetSpace, key, body));
    verify(directoryProbe).requireDirectory(targetEnvironment, CWD);
    verify(directoryProbe).requireCurrent(stamp);
    requestFork(targetSpace, key, body.replace("Forked history", "Different title"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_REUSED"));

    Long session = Long.valueOf(created.get("sessionId").asText());
    Long thread = Long.valueOf(created.get("threadId").asText());
    assertEquals(false, created.has("treeVersion"));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ?", Long.class, targetSpace));
    assertEquals(
        List.of(session),
        jdbc.queryForList(
            "select session_id from chat_space_session where space_id = ?",
            Long.class,
            targetSpace));
    assertEquals(
        List.of(thread),
        jdbc.queryForList(
            "select id from harness_thread where session_id = ?", Long.class, session));
    assertEquals(
        List.of(session),
        jdbc.queryForList(
            "select session_id from session_blob_ref where blob_id = ? and session_id <> ?",
            Long.class,
            blob,
            sourceSession));
    assertEquals(2L, blobAccess.requireActiveFile(fileToken).getRefCount());
  }

  private static String forkBody(
      Long sourceSession, Long sourceThread, Long turnEnd, Long targetEnvironment) {
    return """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Forked history","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s"}
        """
        .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD);
  }

  @Test
  void forksClosedHistoryAcrossSpacesAndReplaysAtomically() throws Exception {
    Long sourceSpace = createSpace("Fork source");
    Long targetSpace = createSpace("Fork target");
    Long other = accounts.create("fork-http-other", "password-123", StudioRole.USER).id();
    Long sourceEnvironment = environment(other, "source-env");
    Long targetEnvironment = environment(actorId, "target-env");
    Long sourceSession = nextId();
    Long sourceThread = nextId();
    Long blob = nextId();
    Long tempReceipt = nextId();
    Long turnEnd =
        seedSource(
            sourceSpace,
            sourceEnvironment,
            sourceSession,
            sourceThread,
            blob,
            tempReceipt,
            token -> new TextMessageContent("See " + ResourceRef.sessionResourceUri(token)));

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
    Long forkSession = Long.valueOf(created.get("sessionId").asText());
    Long forkThread = Long.valueOf(created.get("threadId").asText());
    assertEquals(false, created.has("treeVersion"));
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
            "select count(*) from chat_space_session where space_id = ? and environment_id = ? and cwd = ? and session_id = ? and group_id = (select id from chat_space_group g where g.space_id=chat_space_session.space_id and g.kind='ROOT') and position = 0",
            Integer.class,
            targetSpace,
            targetEnvironment,
            CWD,
            forkSession));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ?", Long.class, targetSpace));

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

    // The Temp archive belongs to the source reference. The formal token is still live because
    // the first Fork holds the Blob, so another Fork of the source can retain that same file.
    new TransactionTemplate(transactions)
        .executeWithoutResult(ignored -> refs.releaseRef(sourceSession, blob));
    assertEquals(
        List.of(),
        jdbc.queryForList(
            "select session_id from temp_upload_archive where temp_upload_id = ?",
            Long.class,
            tempReceipt));
    assertEquals(1L, blobAccess.requireActiveFile(fileToken).getRefCount());
    Long targetGroup = nextId();
    jdbc.update(
        "insert into chat_space_group (id, space_id, parent_group_id, name, position) values (?, ?, (select id from chat_space_group where kind='ROOT' and space_id=?), 'Subfolder', 0)",
        targetGroup,
        targetSpace,
        targetSpace);
    String groupedBody =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s",
         "title":"Grouped fork","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s","groupId":"%s"}
        """
            .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, targetGroup);
    JsonNode grouped = fork(targetSpace, UUID.randomUUID(), groupedBody);
    Long groupedSession = Long.valueOf(grouped.get("sessionId").asText());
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
            .formatted(sourceSession, sourceThread, turnEnd, targetEnvironment, CWD, nextId());
    requestFork(targetSpace, UUID.randomUUID(), missingGroupBody).andExpect(status().isNotFound());
    assertEquals(
        2,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where space_id = ?",
            Integer.class,
            targetSpace));
    assertEquals(2L, blobAccess.requireActiveFile(fileToken).getRefCount());

    deleteSession(targetSpace, groupedSession, targetGroup.toString());
    assertEquals(1L, blobAccess.requireActiveFile(fileToken).getRefCount());
    deleteSession(targetSpace, forkSession, "root");
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> blobAccess.requireActiveFile(fileToken)).code());
    assertEquals(
        List.of(),
        jdbc.queryForList(
            "select session_id from session_blob_ref where blob_id = ?", Long.class, blob));
  }

  private void deleteSession(Long space, Long session, String group) throws Exception {
    mvc.perform(
            delete("/api/chat-spaces/{space}/sessions/{session}", space, session)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .param("expectedGroupId", group))
        .andExpect(status().isNoContent());
    String trash = "/api/chat-spaces/" + space + "/trash/" + session;
    var preview =
        mvc.perform(
                post(trash + "/delete-confirmation").cookie(actorCookie).header("Origin", ORIGIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.treeVersion").doesNotExist())
            .andReturn();
    String token =
        mapper
            .readTree(preview.getResponse().getContentAsString())
            .required("confirmation")
            .asString();
    mvc.perform(
            delete(trash)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .header("Trash-Confirmation", token))
        .andExpect(status().isNoContent());
  }

  private Long seedSource(
      Long sourceSpace,
      Long sourceEnvironment,
      Long session,
      Long thread,
      Long blob,
      Long tempReceipt,
      Function<UUID, AgentMessageContent> sourceContent) {
    jdbc.update(
        "insert into harness_session(id, title, created_at) values (?, 'Fork source session', current_timestamp)",
        session);
    jdbc.update(
        "insert into chat_space_session(workspace_mode, group_id, space_id, position, session_id, environment_id, cwd, created_by_user_id) values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?, 0, ?, ?, '/source/workspace', ?)",
        sourceSpace,
        sourceSpace,
        session,
        sourceEnvironment,
        actorId);
    fileToken =
        new TransactionTemplate(transactions)
            .execute(
                ignored -> {
                  jdbc.update(
                      "insert into storage_blob(id, sha256, size_bytes, media_type, ref_count) values (?, ?, 32, 'image/png', 1)",
                      blob,
                      "a".repeat(64));
                  jdbc.update(
                      "insert into session_blob_ref(session_id, blob_id) values (?, ?)",
                      session,
                      blob);
                  // A saved archive can outlive the host receipt; it needs only the formal FK.
                  jdbc.update(
                      "insert into temp_upload_archive(session_id, temp_upload_id, blob_id) values (?, ?, ?)",
                      session,
                      tempReceipt,
                      blob);
                  return grants.issue(blob);
                });

    BranchSettings settings = new BranchSettings(2L, BuiltinExecution.of(11L, "default"));
    Long root = insertEntry(session, null, new RootPayload(settings), 0);
    Long start =
        insertEntry(
            session, root, new TurnStartPayload(TurnStartReason.INPUT, settings, thread), 1);
    Long message =
        insertEntry(
            session,
            start,
            new MessagePayload(
                new AgentMessage(AgentMessageRole.USER, List.of(sourceContent.apply(fileToken))),
                null,
                null),
            1);
    Long end =
        insertEntry(
            session,
            message,
            new TurnEndPayload(start, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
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

  private Long insertEntry(Long session, Long parent, EntryPayload payload, int pathTurnCount) {
    Long id = nextId();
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

  private Long createSpace(String title) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/chat-spaces")
                    .cookie(actorCookie)
                    .header("Origin", ORIGIN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"title\":\"" + title + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return Long.valueOf(
        mapper.readTree(result.getResponse().getContentAsString()).get("id").asText());
  }

  private Long environment(Long owner, String name) {
    Long id = nextId();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        id,
        owner,
        name + "-" + id.toString().substring(0, 8));
    return id;
  }

  private JsonNode fork(Long targetSpace, UUID key, String body) throws Exception {
    var result = requestFork(targetSpace, key, body).andExpect(status().isOk()).andReturn();
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private ResultActions requestFork(Long targetSpace, UUID key, String body) throws Exception {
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
