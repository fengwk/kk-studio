package fun.fengwk.kkstudio.canvas.infra.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocuments;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.orchestration.UserMessageContentPreparer;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Import(CanvasPlatformTestConfiguration.class)
class CanvasBlobLockOrderIntegrationTest extends PostgresSpringTestSupport {

  private static final long WAIT_SECONDS = 60;
  private static final double[] GEOMETRY = {10, 20, 100, 80};

  @Autowired private CanvasDocuments documents;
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

  /** 画布深删与另一用户的附件消息交叉消费相同 Blob 时不得互相等待。 */
  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void canvasDeletionAndMessageAttachmentConsumptionDoNotDeadlock() throws Exception {
    UUID owner = insertUser("canvas-message-lock");
    UUID session = seedSession();
    UploadRef uploadX = readyUpload(owner, "x.bin", "content-x".getBytes(StandardCharsets.UTF_8));
    UploadRef uploadY = readyUpload(owner, "y.bin", "content-y".getBytes(StandardCharsets.UTF_8));
    transactions.executeWithoutResult(
        status -> {
          blobManager.retain(uploadX.blobId());
          blobManager.retain(uploadY.blobId());
        });
    CanvasFixture canvas = seedCanvas(List.of(uploadX.blobId(), uploadY.blobId()));

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Connection blocker = dataSourceConnection()) {
      int blockerPid = backendPid(blocker);
      lockRow(
          blocker,
          "select id from canvas_resource where id = ? for update",
          canvas.resourceIds().get(1));

      Future<?> deleteCanvas =
          executor.submit(
              () ->
                  transactions.executeWithoutResult(
                      status -> documents.delete(canvas.canvasId(), 0)));
      int deletePid = awaitBlockedBy(blockerPid, "from canvas_resource");

      Future<List<NewThreadCommand>> sendMessage =
          executor.submit(
              () ->
                  transactions.execute(
                      status ->
                          preparer.prepare(
                              owner,
                              session,
                              List.of(message(uploadY.uploadId(), uploadX.uploadId())),
                              null)));
      awaitDoneOrBlockedBy(deletePid, sendMessage);

      blocker.rollback();
      awaitVoid(deleteCanvas);
      List<NewThreadCommand> prepared = awaitMessage(sendMessage);
      assertEquals(2, messageContents(prepared).size());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from canvas_document where id = ?",
              Integer.class,
              canvas.canvasId()));
      assertEquals(0, count("canvas_resource", canvas.canvasId()));
      assertEquals(1L, refCount(uploadX.blobId()));
      assertEquals(1L, refCount(uploadY.blobId()));
    }
  }

  /** 两个画布以相反资源顺序释放同一对原图与派生图 Blob，不得形成相反锁序。 */
  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void originalAndDerivedBlobPairIsLockedInIdOrder() throws Exception {
    UUID original = insertBlob(2L, "image/png");
    UUID derived = insertBlob(3L, "image/png");
    jdbc.update(
        """
        insert into storage_image_model_view (source_blob_id, image_tier, view_blob_id,
            original_width, original_height, display_width, display_height)
        values (?, '720P', ?, 16, 16, 16, 16)
        """,
        original,
        derived);
    CanvasFixture first = seedCanvas(List.of(original, derived));
    CanvasFixture second = seedCanvas(List.of(derived, original));

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Connection blocker = dataSourceConnection()) {
      int blockerPid = backendPid(blocker);
      lockRow(
          blocker,
          "select id from canvas_resource where id = ? for update",
          first.resourceIds().get(1));

      Future<?> deleteFirst =
          executor.submit(
              () ->
                  transactions.executeWithoutResult(
                      status -> documents.delete(first.canvasId(), 0)));
      int firstPid = awaitBlockedBy(blockerPid, "from canvas_resource");

      Future<?> deleteSecond =
          executor.submit(
              () ->
                  transactions.executeWithoutResult(
                      status -> documents.delete(second.canvasId(), 0)));
      awaitDoneOrBlockedBy(firstPid, deleteSecond);

      blocker.rollback();
      awaitVoid(deleteFirst);
      awaitVoid(deleteSecond);
      assertEquals(0L, refCount(original));
      assertEquals(1L, refCount(derived));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from storage_image_model_view where source_blob_id = ?",
              Integer.class,
              original));

      // 回收轮次从原图开始：删除派生关系并释放派生图引用，派生图归零后在下一轮删除行。
      assertEquals(1, blobManager.sweepDeleting());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from storage_image_model_view where source_blob_id = ?",
              Integer.class,
              original));
      assertEquals(0L, refCount(derived));
      assertEquals(1, blobManager.sweepDeleting());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from storage_blob where id in (?, ?)",
              Integer.class,
              original,
              derived));
    }
  }

  private void awaitVoid(Future<?> future) throws Exception {
    try {
      future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      throw new AssertionError(
          "concurrent canvas transaction failed: "
              + (cause == null ? failure.toString() : cause.toString()),
          cause == null ? failure : cause);
    }
  }

  private <T> T awaitWithResult(Future<T> future, String description) throws Exception {
    try {
      return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      throw new AssertionError(
          description + ": " + (cause == null ? failure.toString() : cause.toString()),
          cause == null ? failure : cause);
    }
  }

  private List<NewThreadCommand> awaitMessage(Future<List<NewThreadCommand>> future)
      throws Exception {
    return awaitWithResult(future, "concurrent message preparation failed");
  }

  private void awaitDoneOrBlockedBy(int blockerPid, Future<?> subject) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (subject.isDone()) {
        return;
      }
      if (hasBlockedBy(blockerPid)) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("transaction neither finished nor blocked by backend " + blockerPid);
  }

  private boolean hasBlockedBy(int blockerPid) {
    return !jdbc.query(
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
        .isEmpty();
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

  private UUID insertUser(String username) {
    UUID userId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'x', 'USER')",
        userId,
        username + "-" + userId.toString().substring(0, 12));
    return userId;
  }

  private UUID seedSession() {
    UUID sessionId = UUID.randomUUID();
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, current_timestamp)",
        sessionId,
        "canvas-lock-session");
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

  private CanvasFixture seedCanvas(List<UUID> blobs) {
    CanvasDocument document = documents.create(UUID.randomUUID(), "lock-order-canvas");
    UUID nodeId = UUID.randomUUID();
    jdbc.update(
        "insert into canvas_node (id, canvas_id, name, x, y, width, height)"
            + " values (?, ?, ?, ?, ?, ?, ?)",
        nodeId,
        document.id(),
        "node",
        GEOMETRY[0],
        GEOMETRY[1],
        GEOMETRY[2],
        GEOMETRY[3]);
    List<UUID> resourceIds = new ArrayList<>();
    for (int index = 0; index < blobs.size(); index++) {
      UUID resourceId = UUID.randomUUID();
      resourceIds.add(resourceId);
      jdbc.update(
          "insert into canvas_resource (id, canvas_id, owner_node_id, resource_index, name, blob_id)"
              + " values (?, ?, ?, ?, ?, ?)",
          resourceId,
          document.id(),
          nodeId,
          index,
          "resource-" + index,
          blobs.get(index));
    }
    return new CanvasFixture(document.id(), List.copyOf(resourceIds));
  }

  private UUID insertBlob(long refCount, String mediaType) {
    UUID blobId = UUID.randomUUID();
    String sha256 = (UUID.randomUUID().toString().replace("-", "") + "0".repeat(32));
    jdbc.update(
        "insert into storage_blob (id, sha256, size_bytes, media_type, ref_count)"
            + " values (?, ?, ?, ?, ?)",
        blobId,
        sha256,
        4L,
        mediaType,
        refCount);
    return blobId;
  }

  private long refCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, blobId);
  }

  private int count(String table, UUID canvasId) {
    return jdbc.queryForObject(
        "select count(*) from " + table + " where canvas_id = ?", Integer.class, canvasId);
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

  private record CanvasFixture(UUID canvasId, List<UUID> resourceIds) {}
}
