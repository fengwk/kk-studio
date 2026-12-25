package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageIntegrationSupport;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class UserMessageContentPreparerPostgresLockOrderTest extends PostgresSpringTestSupport {

  private static final long WAIT_SECONDS = 60;

  @Autowired private StorageUploadService uploadService;
  @Autowired private StorageBlobManager blobManager;
  @Autowired private SessionBlobRefManager refManager;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  @MockitoBean private StorageMaintenance storageMaintenance;

  private TransactionTemplate transactions;
  private UserMessageContentPreparer preparer;

  @BeforeEach
  void setUp() {
    s3Storage.clear();
    transactions = new TransactionTemplate(transactionManager);
    preparer =
        new UserMessageContentPreparer(
            refManager, blobManager, uploadService, () -> ImageInputTier.P720, () -> 20);
  }

  /** 两条附件顺序相反的消息并发消费同一对去重 Blob，不得以相反顺序持有行锁。 */
  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void reversedAttachmentOrderDoesNotDeadlock() throws Exception {
    UUID userA = StorageIntegrationSupport.createOwner(jdbc);
    UUID userB = StorageIntegrationSupport.createOwner(jdbc);
    UUID sessionA = seedSession();
    UUID sessionB = seedSession();
    byte[] firstContent = "first-image".getBytes(StandardCharsets.UTF_8);
    byte[] secondContent = "second-image".getBytes(StandardCharsets.UTF_8);
    UploadRef a1 = readyUpload(userA, "a1.bin", firstContent);
    UploadRef a2 = readyUpload(userA, "a2.bin", secondContent);
    UploadRef b1 = readyUpload(userB, "b1.bin", secondContent);
    UploadRef b2 = readyUpload(userB, "b2.bin", firstContent);
    assertEquals(a1.blobId(), b2.blobId());
    assertEquals(a2.blobId(), b1.blobId());

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Connection blocker = dataSourceConnection()) {
      int blockerPid = backendPid(blocker);
      lockRow(blocker, "select id from storage_upload where id = ? for update", a2.uploadId());

      Future<List<NewThreadCommand>> txA =
          executor.submit(
              () ->
                  transactions.execute(
                      status ->
                          preparer.prepare(
                              userA,
                              sessionA,
                              List.of(message(a1.uploadId(), a2.uploadId())),
                              null)));
      int txAPid = awaitBlockedBy(blockerPid, "from storage_upload");

      Future<List<NewThreadCommand>> txB =
          executor.submit(
              () ->
                  transactions.execute(
                      status ->
                          preparer.prepare(
                              userB,
                              sessionB,
                              List.of(message(b1.uploadId(), b2.uploadId())),
                              null)));
      awaitDoneOrBlockedBy(txAPid, txB);

      blocker.rollback();
      List<NewThreadCommand> preparedA = await(txA);
      List<NewThreadCommand> preparedB = await(txB);
      assertEquals(2, messageContents(preparedA).size());
      assertEquals(2, messageContents(preparedB).size());
      assertEquals(2L, refCount(a1.blobId()));
      assertEquals(2L, refCount(a2.blobId()));
    }
  }

  private List<NewThreadCommand> await(Future<List<NewThreadCommand>> future) throws Exception {
    try {
      return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      throw new AssertionError(
          "concurrent message preparation failed: "
              + (cause == null ? failure.toString() : cause.toString()),
          cause == null ? failure : cause);
    }
  }

  private static List<?> messageContents(List<NewThreadCommand> commands) {
    return ((UserMessageCommandPayload) commands.getFirst().payload()).message().contents();
  }

  private static NewThreadCommand message(UUID firstUpload, UUID secondUpload) {
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new AttachmentMessageContent(firstUpload, null),
                    new AttachmentMessageContent(secondUpload, null))));
    return new NewThreadCommand(
        payload, UUID.randomUUID(), ThreadCommandPayloadJsonCodec.requestHash(payload));
  }

  private UUID seedSession() {
    UUID sessionId = UUID.randomUUID();
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, current_timestamp)",
        sessionId,
        "lock-order-session");
    return sessionId;
  }

  private UploadRef readyUpload(UUID owner, String filename, byte[] content) {
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename(filename);
    request.setMediaType("application/octet-stream");
    request.setSizeBytes((long) content.length);
    request.setSha256(Sha256.hex(content));
    StorageUploadDTO pending = uploadService.reserve(request, owner);
    UUID uploadId = UUID.fromString(pending.getId());
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(uploadId), content, "application/octet-stream");
    StorageUploadReadyDTO ready = (StorageUploadReadyDTO) uploadService.complete(uploadId, owner);
    return new UploadRef(uploadId, UUID.fromString(ready.getBlobId()));
  }

  private long refCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, blobId);
  }

  private Connection dataSourceConnection() throws Exception {
    Connection connection = jdbc.getDataSource().getConnection();
    connection.setAutoCommit(false);
    return connection;
  }

  private static void lockRow(Connection connection, String sql, UUID id) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, id);
      try (ResultSet ignored = statement.executeQuery()) {
        assertTrue(ignored.next());
      }
    }
  }

  private static int backendPid(Connection connection) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()");
        ResultSet result = statement.executeQuery()) {
      result.next();
      return result.getInt(1);
    }
  }

  private void awaitDoneOrBlockedBy(int blockerPid, Future<?> subject) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (subject.isDone()) {
        return;
      }
      if (!jdbc.query(
              """
              select pid from pg_stat_activity
              where datname = current_database()
                and state = 'active'
                and wait_event_type = 'Lock'
                and ? = any(pg_blocking_pids(pid))
              limit 1
              """,
              (rs, rowNum) -> rs.getInt(1),
              blockerPid)
          .isEmpty()) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("transaction neither finished nor blocked by backend " + blockerPid);
  }

  private int awaitBlockedBy(int blockerPid, String queryFragment) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    String sql =
        """
        select activity.pid
        from pg_stat_activity activity
        where activity.datname = current_database()
          and activity.state = 'active'
          and activity.wait_event_type = 'Lock'
          and activity.query ilike ?
          and ? = any(pg_blocking_pids(activity.pid))
        order by activity.query_start
        limit 1
        """;
    while (System.nanoTime() < deadline) {
      List<Integer> pids =
          jdbc.query(sql, (rs, rowNum) -> rs.getInt(1), "%" + queryFragment + "%", blockerPid);
      if (!pids.isEmpty()) {
        return pids.getFirst();
      }
      Thread.onSpinWait();
    }
    throw new AssertionError(
        "no query containing '" + queryFragment + "' blocked by backend " + blockerPid);
  }

  private record UploadRef(UUID uploadId, UUID blobId) {}
}
