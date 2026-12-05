package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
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
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.storage.persistence.TempUploadReceiptRepository;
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

/** Real PostgreSQL coverage for Temp receipt consumption inside Harness session-send admission. */
class TempUploadReceiptHarnessAdmissionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String AGENT = "default-assistant";
  private static final String SHA256 = "a".repeat(64);
  private static final String CREATE_REQUEST_HASH = "b".repeat(64);
  private static final String CWD = "/work/chat";
  private static final BranchSettings SETTINGS =
      new BranchSettings(
          AGENT, BuiltinExecution.of(new ModelSelection("acceptance-stub", "default")));

  @Autowired private HarnessCommandAcceptanceOrchestrator acceptance;
  @Autowired private TempUploadReceiptService receipts;
  @Autowired private TempUploadReceiptRepository receiptRepository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void exactHarnessSessionReplayDoesNotConsumeTheReceiptAgain() {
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
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
    UUID idempotencyKey = UUID.randomUUID();
    Binding binding = new Binding(actor, space, null, CREATE_REQUEST_HASH, environment, CWD);
    receipts.register(
        new Registration(
            binding,
            receiptId,
            "notes.txt",
            "text/plain",
            14,
            SHA256,
            Instant.now().plus(Duration.ofHours(1))));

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
          acceptance.createSession(actor, request, binding);
          status.setRollbackOnly();
        });
    assertFalse(receiptRepository.find(receiptId).orElseThrow().consumed());
    AcceptedCommands accepted =
        writes.execute(status -> acceptance.createSession(actor, request, binding));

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
        writes.execute(status -> acceptance.createSession(actor, request, binding));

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
}
