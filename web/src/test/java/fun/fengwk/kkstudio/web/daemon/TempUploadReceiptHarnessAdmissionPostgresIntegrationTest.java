package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator.CreationBinding;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.storage.persistence.TempUploadReceiptRepository;
import fun.fengwk.kkstudio.platform.storage.service.TempCreationBindingHash;
import fun.fengwk.kkstudio.platform.storage.service.TempUploadReceiptService;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Real PostgreSQL coverage for Temp receipt consumption inside Harness session-send admission. */
class TempUploadReceiptHarnessAdmissionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String AGENT = "default-assistant";
  private static final String SHA256 = "a".repeat(64);
  private static final UUID CREATE_KEY = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
  private static final UUID OTHER_CREATE_KEY =
      UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
  private static final String CWD = "/work/chat";
  private static final BranchSettings SETTINGS =
      new BranchSettings(
          AGENT, BuiltinExecution.of(new ModelSelection("acceptance-stub", "default")));

  @Autowired private HarnessCommandAcceptanceOrchestrator acceptance;
  @Autowired private HarnessTurnAuthorization authorization;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private TempUploadReceiptService receipts;
  @Autowired private TempUploadReceiptRepository receiptRepository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void exactHarnessSessionReplayDoesNotConsumeTheReceiptAgain() {
    var scope = scope();
    UUID actor = scope.actor();
    UUID space = scope.space();
    UUID environment = scope.environment();
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID idempotencyKey = UUID.randomUUID();
    Binding binding = creationReceiptBinding(actor, space, CREATE_KEY, environment);
    UUID receiptId = register(binding);
    CreationBinding creation = new CreationBinding(space, CREATE_KEY, environment, CWD);

    NewThreadCommand rawCommand =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TempReceiptMessageContent(receiptId),
                        new TextMessageContent("Read the attached note")))),
            idempotencyKey);
    AcceptCommandsCommand request =
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.NewRootSession(session, thread, SETTINGS, false),
            List.of(rawCommand));
    TransactionTemplate writes = new TransactionTemplate(transactionManager);

    // A failure by the placement owner after admission must roll the receipt back too.
    writes.executeWithoutResult(
        status -> {
          acceptance.createSession(actor, request, creation);
          status.setRollbackOnly();
        });
    assertFalse(receiptRepository.find(receiptId).orElseThrow().consumed());
    assertEquals(
        "TEMP_RECEIPT_BINDING_MISMATCH",
        assertThrows(
                DomainException.class,
                () ->
                    writes.execute(
                        status ->
                            acceptance.createSession(
                                actor,
                                request,
                                new CreationBinding(space, OTHER_CREATE_KEY, environment, CWD))))
            .reason());
    assertFalse(receiptRepository.find(receiptId).orElseThrow().consumed());
    AcceptedCommands accepted =
        writes.execute(status -> acceptance.createSession(actor, request, creation));

    assertFalse(accepted.replayed());
    assertEquals(1, accepted.acceptedCommands().size());
    List<AgentMessageContent> durableContents =
        assertInstanceOf(
                UserMessageCommandPayload.class, accepted.acceptedCommands().getFirst().payload())
            .message()
            .contents();
    assertEquals(
        List.of(
            new TempFileMessageContent(
                receiptId,
                "notes.txt",
                ".kk-studio/temp/" + environment + "/" + receiptId + "/notes.txt"),
            new TextMessageContent("Read the attached note")),
        durableContents);
    assertTrue(receiptRepository.find(receiptId).orElseThrow().consumed());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id = ?",
            Integer.class,
            thread));

    // Replay after expiry proves acceptance consults the stored raw request hash, not the one-use
    // proof.
    jdbc.update(
        """
        update storage_upload
        set created_at = statement_timestamp() - interval '2 minutes',
            consumed_at = statement_timestamp() - interval '90 seconds',
            expires_at = statement_timestamp() - interval '1 minute'
        where id = ?
        """,
        receiptId);
    OffsetDateTime expiredConsumedAt =
        jdbc.queryForObject(
            "select consumed_at from storage_upload where id = ?", OffsetDateTime.class, receiptId);
    AcceptedCommands replayed =
        writes.execute(status -> acceptance.createSession(actor, request, creation));

    assertTrue(replayed.replayed());
    assertEquals(accepted.acceptedCommands(), replayed.acceptedCommands());
    assertTrue(receiptRepository.find(receiptId).orElseThrow().consumed());
    assertEquals(
        expiredConsumedAt,
        jdbc.queryForObject(
            "select consumed_at from storage_upload where id = ?",
            OffsetDateTime.class,
            receiptId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id = ?",
            Integer.class,
            thread));
  }

  @Test
  void openingTurnCreationConsumesCreationBoundTempReceipt() {
    var scope = scope();
    UUID actor = scope.actor();
    UUID space = scope.space();
    UUID environment = scope.environment();
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID receiptId = register(creationReceiptBinding(actor, space, CREATE_KEY, environment));
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?", UUID.class, actor, AGENT);
    var agent =
        new TurnIdentity.AgentSnapshot(agentId, actor, "fixture", "builtin", SETTINGS, "{}");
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
            new TurnIdentity.Placement(environment, CWD),
            "test-grant");
    TransactionTemplate writes = new TransactionTemplate(transactionManager);
    var differentKeyOpening =
        new OpeningTurn(
            actor,
            OTHER_CREATE_KEY,
            null,
            message,
            agent,
            new TurnIdentity.Placement(environment, CWD),
            "test-grant");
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

    TurnReceipt accepted =
        writes.execute(
            status ->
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
                    .orElseThrow());

    assertEquals(session, accepted.sessionId());
    assertTrue(receiptRepository.find(receiptId).orElseThrow().consumed());
    var queued = store.transaction(tx -> tx.commands().listQueued(thread));
    assertEquals(1, queued.size());
    List<AgentMessageContent> durableContents =
        assertInstanceOf(UserMessageCommandPayload.class, queued.getFirst().payload())
            .message()
            .contents();
    assertEquals(
        List.of(
            new TempFileMessageContent(
                receiptId,
                "notes.txt",
                ".kk-studio/temp/" + environment + "/" + receiptId + "/notes.txt"),
            new TextMessageContent("Read the attached note")),
        durableContents);
  }

  @Test
  void startAndConcurrentAppendsConsumeOnlyAuthorizedReceiptsAndReplay() throws Exception {
    var scope = scope();
    var root = seedThreadBaseline(store);
    UUID actor = scope.actor();
    jdbc.update(
        "insert into chat_space_member(chat_space_id,user_id,role) values (?,?,'OWNER')",
        scope.space(),
        actor);
    jdbc.update(
        """
        insert into chat_space_item(chat_space_id,position,harness_session_id,created_by_user_id,environment_id,cwd)
        values (?,0,?,?,?,?)
        """,
        scope.space(),
        root.sessionId(),
        actor,
        scope.environment(),
        CWD);
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?", UUID.class, actor, AGENT);
    var snapshot =
        new TurnIdentity.AgentSnapshot(agentId, actor, "fixture", "builtin", SETTINGS, "{}");
    var writes = new TransactionTemplate(transactionManager);
    var binding =
        new Binding(actor, scope.space(), root.sessionId(), null, scope.environment(), CWD);
    UUID invalid =
        register(
            new Binding(
                actor, scope.space(), root.sessionId(), null, scope.environment(), "/other"));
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
    UUID openingReceipt = register(binding);
    UUID openingKey = UUID.randomUUID();
    TurnReceipt opened =
        start(writes, root.threadId(), root.rootEntryId(), snapshot, openingKey, openingReceipt);
    assertTrue(receiptRepository.find(openingReceipt).orElseThrow().consumed());
    assertEquals(
        opened,
        start(writes, root.threadId(), root.rootEntryId(), snapshot, openingKey, openingReceipt));

    UUID appendReceipt = register(binding);
    var target = runtime.findActiveTurn(root.threadId()).orElseThrow();
    var first =
        new TurnCommand.Append(
            root.threadId(), actor, UUID.randomUUID(), opened.turnId(), message(appendReceipt));
    var second =
        new TurnCommand.Append(
            root.threadId(), actor, UUID.randomUUID(), opened.turnId(), first.message());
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

  private TurnReceipt start(
      TransactionTemplate writes,
      UUID thread,
      UUID head,
      TurnIdentity.AgentSnapshot snapshot,
      UUID key,
      UUID receipt) {
    return writes.execute(
        status -> {
          var grant = authorization.lockStart(snapshot.ownerId(), thread, snapshot.agentId());
          return acceptance.submitTurn(
              new TurnCommand.Start(
                  thread,
                  snapshot.ownerId(),
                  key,
                  head,
                  snapshot.agentId(),
                  null,
                  message(receipt),
                  snapshot,
                  grant.placement(),
                  grant.authorizationSource()),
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

  private static AgentMessage message(UUID receipt) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TempReceiptMessageContent(receipt)));
  }

  private void insertPlacement(Scope scope, UUID session) {
    jdbc.update(
        "insert into chat_space_item(chat_space_id,position,harness_session_id,created_by_user_id,environment_id,cwd) values (?,0,?,?,?,?)",
        scope.space(),
        session,
        scope.actor(),
        scope.environment(),
        CWD);
  }

  private static Binding creationReceiptBinding(
      UUID actor, UUID space, UUID createKey, UUID environment) {
    return new Binding(
        actor,
        space,
        null,
        TempCreationBindingHash.sha256(actor, space, createKey),
        environment,
        CWD);
  }

  private UUID register(Binding binding) {
    return receipts.register(
        new Registration(
            binding,
            UUID.randomUUID(),
            "notes.txt",
            "text/plain",
            14,
            SHA256,
            Instant.now().plus(Duration.ofHours(1))));
  }

  private record Scope(UUID actor, UUID space, UUID environment) {}

  private Scope scope() {
    UUID actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            UUID.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    UUID space = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    jdbc.update("insert into chat_space(id, title) values (?, 'Temp send')", space);
    jdbc.update(
        "insert into environment(id, owner_user_id, name, daemon_config) values (?, ?, 'target', '{}'::jsonb)",
        environment,
        actor);
    return new Scope(actor, space, environment);
  }
}
