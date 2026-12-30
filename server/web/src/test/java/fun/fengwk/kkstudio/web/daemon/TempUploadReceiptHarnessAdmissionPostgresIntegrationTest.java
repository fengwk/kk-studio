package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.TempAttachmentArchiveService;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempArchiveStager;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestIds;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Real PostgreSQL coverage for Temp receipt consumption inside Harness session-send admission. */
@Import(WebStorageS3TestConfiguration.class)
class TempUploadReceiptHarnessAdmissionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String AGENT = "default-assistant";
  private static final byte[] TEMP_BYTES = "notes for chat".getBytes(StandardCharsets.UTF_8);
  private static final UUID CREATE_KEY = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
  private static final UUID OTHER_CREATE_KEY =
      UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
  private static final String CWD = "/work/chat";
  private static final BranchSettings SETTINGS =
      new BranchSettings(2L, BuiltinExecution.of(11L, "default"));

  @Autowired private HarnessCommandAcceptanceOrchestrator acceptance;
  @Autowired private HarnessTurnAuthorization authorization;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private TempUploadReceiptService receipts;
  @Autowired private TempUploadReceiptRepository receiptRepository;
  @Autowired private StudioNoiseKeys studioIdentity;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private TempAttachmentArchiveService archives;
  @Autowired private StorageUploadService uploads;
  @MockitoBean private TempArchiveStager stager;

  @Test
  void openingTurnCreationConsumesCreationBoundTempReceipt() {
    var scope = scope();
    Long actor = scope.actor();
    Long space = scope.space();
    Long environment = scope.environment();
    Long session = nextId();
    Long thread = nextId();
    Long receiptId = register(creationReceiptBinding(actor, space, CREATE_KEY, environment));
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?", Long.class, actor, AGENT);
    var agent = new TurnIdentity.AgentRef(agentId, actor, "builtin");
    var message =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                new TempReceiptMessageContent(receiptId),
                new TextMessageContent("Read the attached note")));
    var opening =
        new OpeningTurn(
            actor,
            CREATE_KEY,
            null,
            message,
            agent,
            new TurnIdentity.Placement(environment, actor, CWD),
            space);
    TransactionTemplate writes = new TransactionTemplate(transactionManager);
    var differentKeyOpening =
        new OpeningTurn(
            actor,
            OTHER_CREATE_KEY,
            null,
            message,
            agent,
            new TurnIdentity.Placement(environment, actor, CWD),
            space);
    assertEquals(
        "TEMP_RECEIPT_BINDING_MISMATCH",
        assertThrows(
                DomainException.class,
                () ->
                    writes.execute(
                        status ->
                            acceptance.createSession(
                                session,
                                thread,
                                "Temp creation",
                                SETTINGS,
                                differentKeyOpening,
                                createdSession -> insertPlacement(scope, createdSession),
                                null,
                                space)))
            .reason());
    assertFalse(receiptRepository.find(receiptId).orElseThrow().consumed());

    Supplier<TurnReceipt> admit =
        () ->
            acceptance
                .createSession(
                    session,
                    thread,
                    "Temp creation",
                    SETTINGS,
                    opening,
                    createdSession -> insertPlacement(scope, createdSession),
                    null,
                    space)
                .orElseThrow();
    writes.executeWithoutResult(
        status -> {
          admit.get();
          status.setRollbackOnly();
        });
    assertFalse(receiptRepository.find(receiptId).orElseThrow().consumed());
    TurnReceipt accepted = writes.execute(status -> admit.get());
    assertEquals(session, accepted.sessionId());
    assertEquals(thread, receiptRepository.find(receiptId).orElseThrow().consumedByThreadId());
    var queued = store.transaction(tx -> tx.commands().listQueued(thread));
    assertEquals(1, queued.size());
    List<AgentMessageContent> durableContents =
        assertInstanceOf(UserMessageCommandPayload.class, queued.getFirst().payload())
            .message()
            .contents();
    UUID managedEntry =
        receiptRepository.find(receiptId).orElseThrow().registration().managedEntryId();
    assertEquals(
        List.of(
            new TempFileMessageContent(
                receiptId,
                "notes.txt",
                ".kk-studio/temp/"
                    + studioIdentity.deploymentId()
                    + "/"
                    + environment
                    + "/"
                    + managedEntry
                    + "/notes.txt"),
            new TextMessageContent("Read the attached note")),
        durableContents);

    // Exact replay must not revalidate or consume the expired proof or insert placement again.
    jdbc.update(
        """
        update temp_upload
        set created_at = statement_timestamp() - interval '2 minutes',
            consumed_at = statement_timestamp() - interval '90 seconds',
            expires_at = statement_timestamp() - interval '1 minute'
        where id = ?
        """,
        receiptId);
    OffsetDateTime consumedAt = receiptConsumedAt(receiptId);
    assertEquals(accepted, writes.execute(status -> admit.get()));
    assertEquals(consumedAt, receiptConsumedAt(receiptId));
    assertEquals(queued, store.transaction(tx -> tx.commands().listQueued(thread)));
  }

  private OffsetDateTime receiptConsumedAt(Long receiptId) {
    return jdbc.queryForObject(
        "select consumed_at from temp_upload where id = ?", OffsetDateTime.class, receiptId);
  }

  @Test
  void startAndConcurrentAppendsConsumeOnlyAuthorizedReceiptsAndReplay() throws Exception {
    var scope = scope();
    var root = seedThreadBaseline(store);
    Long actor = scope.actor();
    jdbc.update(
        """
        insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd)
        values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,0,?,?,?,?)
        """,
        scope.space(),
        scope.space(),
        root.sessionId(),
        actor,
        scope.environment(),
        CWD);
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?", Long.class, actor, AGENT);
    var snapshot = new TurnIdentity.AgentRef(agentId, actor, "builtin");
    var writes = new TransactionTemplate(transactionManager);
    var binding =
        new Binding(
            actor,
            scope.space(),
            root.sessionId(),
            root.threadId(),
            null,
            scope.environment(),
            CWD);
    Long invalid =
        register(
            new Binding(
                actor,
                scope.space(),
                root.sessionId(),
                root.threadId(),
                null,
                scope.environment(),
                "/other"));
    assertEquals(
        "TEMP_RECEIPT_BINDING_MISMATCH",
        assertThrows(
                DomainException.class,
                () ->
                    start(
                        writes,
                        root.threadId(),
                        root.rootEntryId(),
                        snapshot,
                        UUID.randomUUID(),
                        invalid))
            .reason());
    assertFalse(receiptRepository.find(invalid).orElseThrow().consumed());
    Long openingReceipt = register(binding);
    UUID openingKey = UUID.randomUUID();
    TurnReceipt opened =
        start(writes, root.threadId(), root.rootEntryId(), snapshot, openingKey, openingReceipt);
    assertTrue(receiptRepository.find(openingReceipt).orElseThrow().consumed());
    assertEquals(
        opened,
        start(writes, root.threadId(), root.rootEntryId(), snapshot, openingKey, openingReceipt));

    Long appendReceipt = register(binding);
    var target = runtime.findActiveTurn(root.threadId()).orElseThrow();
    var first =
        new TurnCommand.Append(
            root.threadId(), actor, UUID.randomUUID(), opened.controlId(), message(appendReceipt));
    var second =
        new TurnCommand.Append(
            root.threadId(), actor, UUID.randomUUID(), opened.controlId(), first.message());
    var startTogether = new CyclicBarrier(2);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var left = threads.submit(() -> compete(startTogether, writes, first, target));
      var right = threads.submit(() -> compete(startTogether, writes, second, target));
      var leftResult = left.get(15, TimeUnit.SECONDS);
      var rightResult = right.get(15, TimeUnit.SECONDS);
      if (leftResult == null) {
        assertNotNull(rightResult);
        assertEquals(rightResult, append(writes, second, target));
      } else {
        assertNull(rightResult);
        assertEquals(leftResult, append(writes, first, target));
      }
    }
    assertTrue(receiptRepository.find(appendReceipt).orElseThrow().consumed());
    var queued = store.transaction(tx -> tx.commands().listQueued(root.threadId()));
    assertEquals(2, queued.size());
    for (var command : queued) {
      var payload = assertInstanceOf(UserMessageCommandPayload.class, command.payload());
      assertInstanceOf(TempFileMessageContent.class, payload.message().contents().getFirst());
    }
  }

  @Test
  void sameCwdBranchesRejectSwappedReceiptsAndBranchCreationUsesPrebindingKey() {
    var scope = scope();
    var root = seedThreadBaseline(store);
    Long actor = scope.actor();
    insertPlacement(scope, root.sessionId());
    Long branchThread = nextId();
    jdbc.update(
        "insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version) values (?,?,null,?,?,?,?,'USER','RUNNABLE',1,0)",
        branchThread,
        root.sessionId(),
        root.rootEntryId(),
        "b".repeat(64),
        "same-cwd-branch",
        branchThread);
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?", Long.class, actor, AGENT);
    var snapshot = new TurnIdentity.AgentRef(agentId, actor, "builtin");
    var writes = new TransactionTemplate(transactionManager);

    Binding branchABinding =
        new Binding(
            actor,
            scope.space(),
            root.sessionId(),
            root.threadId(),
            null,
            scope.environment(),
            CWD);
    Long receiptA = register(branchABinding);
    assertEquals(
        "TEMP_RECEIPT_BINDING_MISMATCH",
        assertThrows(
                DomainException.class,
                () ->
                    start(
                        writes,
                        branchThread,
                        root.rootEntryId(),
                        snapshot,
                        UUID.randomUUID(),
                        receiptA))
            .reason());
    assertFalse(receiptRepository.find(receiptA).orElseThrow().consumed());
    start(writes, root.threadId(), root.rootEntryId(), snapshot, UUID.randomUUID(), receiptA);
    assertEquals(
        root.sessionId(), receiptRepository.find(receiptA).orElseThrow().consumedBySessionId());
    assertEquals(
        root.threadId(),
        receiptRepository.find(receiptA).orElseThrow().registration().binding().targetThreadId());

    UUID branchKey = UUID.randomUUID();
    Long branchReceipt =
        register(creationReceiptBinding(actor, scope.space(), branchKey, scope.environment()));
    UUID managedEntry =
        receiptRepository.find(branchReceipt).orElseThrow().registration().managedEntryId();
    var branchSource = seedThreadBaseline(store);
    Long managedSession = branchSource.sessionId();
    jdbc.update(
        """
        insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id)
        values ('MANAGED',(select id from chat_space_group where kind='ROOT' and space_id=?),?,1,?,?,?)
        """,
        scope.space(),
        scope.space(),
        managedSession,
        actor,
        scope.environment());
    insertManagedWorkspace(managedSession, branchSource.threadId(), CWD);
    Long branchTurnEnd = nextId();
    seedClosedTurn(
        scope,
        branchSource.sessionId(),
        branchSource.threadId(),
        branchSource.rootEntryId(),
        branchTurnEnd,
        snapshot);
    Long createdThread = nextId();
    var message = message(branchReceipt);
    var opening =
        new OpeningTurn(
            actor,
            branchKey,
            null,
            message,
            snapshot,
            new TurnIdentity.Placement(scope.environment(), actor, CWD),
            scope.space());
    writes.executeWithoutResult(
        status ->
            acceptance.createExecutionBranch(
                branchSource.threadId(),
                branchTurnEnd,
                null,
                createdThread,
                "Branch",
                opening,
                null));
    var consumed = receiptRepository.find(branchReceipt).orElseThrow();
    assertTrue(consumed.consumed());
    assertEquals(branchSource.sessionId(), consumed.consumedBySessionId());
    assertEquals(branchReceipt, consumed.id());
    assertEquals(managedEntry, consumed.registration().managedEntryId());
    assertEquals(createdThread, consumed.consumedByThreadId());
    assertEquals(
        createdThread,
        store.transaction(tx -> tx.threads().find(createdThread)).orElseThrow().id());

    // A sibling root at the receipt cwd cannot substitute for the actual consuming root.
    assertArchiveDirectoryDenied(scope, managedSession, branchReceipt);
    insertManagedWorkspace(managedSession, createdThread, "/work/other-branch");
    assertArchiveDirectoryDenied(scope, managedSession, branchReceipt);
    verifyNoInteractions(stager);

    jdbc.update(
        "update chat_space_thread_workspace set cwd=? where thread_id=?", CWD, createdThread);
    assertArchiveAndReplay(scope, managedSession, branchReceipt);
    assertArchiveAndReplay(scope, root.sessionId(), receiptA);
  }

  private void assertArchiveDirectoryDenied(Scope scope, Long session, Long receipt) {
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> archives.archive(scope.actor(), scope.space(), session, receipt))
            .code());
    assertNull(archives.find(scope.actor(), scope.space(), session, receipt));
  }

  private void assertArchiveAndReplay(Scope scope, Long session, Long receipt) {
    var source = receipts.reference(receiptRepository.find(receipt).orElseThrow().registration());
    when(stager.stage(scope.actor(), scope.space(), receipt, source))
        .thenAnswer(
            ignored ->
                uploads.stageTemp(
                    source.filename(),
                    source.mediaType(),
                    source.sizeBytes(),
                    source.sha256(),
                    new ByteArrayInputStream(TEMP_BYTES)));
    Long blob = archives.archive(scope.actor(), scope.space(), session, receipt);
    assertNotNull(blob);
    jdbc.update("delete from temp_upload where id=?", receipt);
    assertEquals(blob, archives.find(scope.actor(), scope.space(), session, receipt));
    assertEquals(blob, archives.requireDownload(scope.actor(), scope.space(), session, receipt));
    assertEquals(blob, archives.archive(scope.actor(), scope.space(), session, receipt));
    verify(stager).stage(scope.actor(), scope.space(), receipt, source);
  }

  private void insertManagedWorkspace(Long session, Long thread, String cwd) {
    jdbc.update(
        "insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit) values (?,?,?,?)",
        session,
        thread,
        cwd,
        "a".repeat(40));
  }

  private void seedClosedTurn(
      Scope scope,
      Long sessionId,
      Long threadId,
      Long rootEntryId,
      Long turnEndId,
      TurnIdentity.AgentRef agent) {
    store.transaction(
        tx -> {
          var now = tx.now();
          Long start = nextId();
          Long user = nextId();
          Long answer = nextId();
          var identity =
              new TurnIdentity(
                  start,
                  scope.actor(),
                  scope.space(),
                  agent,
                  new TurnIdentity.Placement(scope.environment(), scope.actor(), CWD),
                  List.of(),
                  0L);
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, threadId, identity),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      sessionId,
                      start,
                      new MessagePayload(AgentMessage.user("question"), null, null),
                      now));
          tx.entries().insert(new Entry(answer, sessionId, user, assistantPayload(), now));
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      sessionId,
                      answer,
                      new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                      now));
          tx.threads()
              .update(tx.threads().lock(threadId).orElseThrow().advanceHead(turnEndId, now));
          return null;
        });
  }

  private TurnReceipt start(
      TransactionTemplate writes,
      Long thread,
      Long head,
      TurnIdentity.AgentRef snapshot,
      UUID key,
      Long receipt) {
    return writes.execute(
        status -> {
          var grant = authorization.lockStart(snapshot.ownerId(), thread, snapshot.agentId());
          return acceptance.submitTurn(
              new TurnCommand.Start(
                  thread,
                  snapshot.ownerId(),
                  key,
                  head,
                  null,
                  message(receipt),
                  snapshot,
                  grant.placement(),
                  grant.spaceId(),
                  null),
              null,
              null);
        });
  }

  private TurnReceipt compete(
      CyclicBarrier ready,
      TransactionTemplate writes,
      TurnCommand.Append command,
      TurnIdentity target)
      throws Exception {
    ready.await(10, TimeUnit.SECONDS);
    try {
      return append(writes, command, target);
    } catch (DomainException rejected) {
      assertEquals("TEMP_RECEIPT_CONSUMED", rejected.reason());
      return null;
    }
  }

  private TurnReceipt append(
      TransactionTemplate writes, TurnCommand.Append command, TurnIdentity target) {
    return writes.execute(
        status -> {
          authorization.lockActive(command.actorId(), command.threadId(), target);
          return acceptance.submitTurn(command, null, target);
        });
  }

  private static AgentMessage message(Long receipt) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TempReceiptMessageContent(receipt)));
  }

  private void insertPlacement(Scope scope, Long session) {
    jdbc.update(
        "insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd) values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,(select coalesce(max(position)+1,0) from chat_space_session where space_id=?),?,?,?,?)",
        scope.space(),
        scope.space(),
        scope.space(),
        session,
        scope.actor(),
        scope.environment(),
        CWD);
  }

  private static Binding creationReceiptBinding(
      Long actor, Long space, UUID createKey, Long environment) {
    return new Binding(
        actor,
        space,
        null,
        null,
        TempRelayAuthorization.creationKeyHash(actor, space, createKey),
        environment,
        CWD);
  }

  private Long register(Binding binding) {
    return receipts.register(
        new Registration(
            binding,
            UUID.randomUUID(),
            "notes.txt",
            "text/plain",
            TEMP_BYTES.length,
            Sha256.hex(TEMP_BYTES),
            Instant.now().plus(Duration.ofHours(1))));
  }

  private record Scope(Long actor, Long space, Long environment) {}

  private Scope scope() {
    Long actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            Long.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    Long space = nextId();
    Long environment = nextId();
    jdbc.update("insert into chat_space(id, title) values (?, 'Temp send')", space);
    WebTestIds.groups(jdbc, space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, 'target', '{}'::jsonb)",
        environment,
        actor);
    return new Scope(actor, space, environment);
  }
}
