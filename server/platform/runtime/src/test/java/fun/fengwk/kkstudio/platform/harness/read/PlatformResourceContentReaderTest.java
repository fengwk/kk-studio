package fun.fengwk.kkstudio.platform.harness.read;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import javax.sql.DataSource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** 文件凭据与 Blob 可用性校验先于外部流 IO。 */
class PlatformResourceContentReaderTest {

  private static final UUID FILE_TOKEN = new UUID(2, 1);
  private static final Long BLOB_ID = 5678L;
  private StorageFileGrants grants;
  private StorageBlobManager blobManager;
  private StorageBlobContentService blobs;
  private PlatformResourceContentReader reader;

  @BeforeEach
  void setUp() {
    grants = mock(StorageFileGrants.class);
    blobManager = mock(StorageBlobManager.class);
    blobs = mock(StorageBlobContentService.class);
    reader =
        new PlatformResourceContentReader(
            blobManager, blobs, TransactionOperations.withoutTransaction(), grants);
    when(grants.resolve(FILE_TOKEN)).thenReturn(Optional.of(BLOB_ID));
    when(blobManager.getBlob(BLOB_ID)).thenAnswer(invocation -> activeBlob());
  }

  @Test
  void rejectsMissingFileTokenBeforeOpeningBlob() {
    var error = assertThrows(PlatformReadException.class, () -> read(null));
    assertEquals("fileToken must not be null", error.getMessage());
    verifyNoInteractions(grants, blobManager, blobs);
  }

  /** 测试意图：执行上下文必须携带冻结的消费者媒体能力，缺失时以明确错误拒绝而不是静默按文本处理。 */
  @Test
  void rejectsMissingFrozenMediaCapabilities() {
    assertThrows(
        NullPointerException.class,
        () ->
            reader.readResource(
                null,
                FILE_TOKEN,
                null,
                null,
                null,
                "resource",
                ReadDeadline.after(Duration.ofSeconds(60))));
    verifyNoInteractions(blobs);
  }

  /** 测试意图：deadline 为 null 时在入口直接拒绝。 */
  @Test
  void rejectsNullDeadline() {
    assertThrows(
        NullPointerException.class,
        () ->
            reader.readResource(
                TurnMediaCapabilities.NONE, FILE_TOKEN, null, null, null, "resource", null));
  }

  @Test
  void readingResourceResolvesFileToken() {
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any())).thenReturn("1|blob-content");

    assertTrue(read(FILE_TOKEN).contains("1|blob-content"));
    verify(grants).resolve(FILE_TOKEN);
  }

  /** 测试意图：无法解析的文件凭据不会触达 Blob 查询。 */
  @Test
  void rejectsUnresolvedFileTokenBeforeBlobLookup() {
    when(grants.resolve(FILE_TOKEN)).thenReturn(Optional.empty());
    assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN));
    verifyNoInteractions(blobManager, blobs);
  }

  /** 测试意图：不存在或已释放的资源不会被读取。 */
  @Test
  void rejectsMissingBlob() {
    when(blobManager.getBlob(BLOB_ID)).thenReturn(null);
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("resource is not available"));
    verifyNoInteractions(blobs);
  }

  /** 测试意图：存储异常、空结果与非法编码分别输出明确错误，不能产生伪造的空文本。 */
  @Test
  void reportsUnavailableAndInvalidContent() {
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("content is unavailable"));

    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenThrow(new IllegalStateException("storage unavailable"));
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("failed to read resource"));

    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenAnswer(
            invocation -> {
              Function<InputStream, String> callback = invocation.getArgument(2);
              return callback.apply(new ByteArrayInputStream(new byte[] {0}));
            });
    PlatformReadException binary =
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN));
    assertEquals(
        "resource is a binary file (it contains NUL bytes); read supports text files, directories"
            + " and supported media.",
        binary.getMessage());
  }

  /** 测试意图：缺少 MIME 元数据时按普通文本读取，避免空类型触发媒体送达路径。 */
  @Test
  void readsBlobWithMissingMediaTypeAsText() {
    StorageBlob blob = activeBlob();
    blob.setMediaType(null);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(blob);
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any())).thenReturn("1|blob-content");

    assertTrue(read(FILE_TOKEN).contains("1|blob-content"));
  }

  /** 测试意图：底层 Blob 缺失转换为资源 404，其它领域错误原样传播。 */
  @Test
  void mapsMissingBlobAndPreservesOtherDomainErrors() {
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenThrow(DomainException.notFound("blob"));
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("resource not found"));

    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenThrow(DomainException.notFound("other"));
    assertThrows(DomainException.class, () -> read(FILE_TOKEN));
  }

  /** 测试意图：只在保留 Blob 流的生命周期内执行文本窗口投影。 */
  @Test
  void formatsAuthorizedStream() {
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenAnswer(
            invocation -> {
              Function<InputStream, String> callback = invocation.getArgument(2);
              return callback.apply(
                  new ByteArrayInputStream("blob-content".getBytes(StandardCharsets.UTF_8)));
            });
    assertTrue(read(FILE_TOKEN).contains("1|blob-content"));
  }

  @Test
  void consumesStreamOutsideTransaction() throws SQLException {
    DataSource dataSource = mock(DataSource.class);
    when(dataSource.getConnection())
        .thenAnswer(
            invocation -> {
              Connection connection = mock(Connection.class);
              when(connection.getAutoCommit()).thenReturn(true);
              return connection;
            });
    var transactions = new DataSourceTransactionManager(dataSource);
    when(grants.resolve(FILE_TOKEN))
        .thenAnswer(
            invocation -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              return Optional.of(BLOB_ID);
            });
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenAnswer(
            invocation -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              Function<InputStream, String> callback = invocation.getArgument(2);
              return callback.apply(
                  new ByteArrayInputStream("blob-content".getBytes(StandardCharsets.UTF_8)));
            });

    // Use the production bean so the assertion exercises Spring transaction advice.
    try (var context = new AnnotationConfigApplicationContext()) {
      context.register(PlatformReadConfiguration.class, TransactionConfiguration.class);
      context.registerBean(PlatformTransactionManager.class, () -> transactions);
      context.registerBean(StorageFileGrants.class, () -> grants);
      context.registerBean(StorageBlobManager.class, () -> blobManager);
      context.registerBean(StorageBlobContentService.class, () -> blobs);
      context.refresh();
      reader = context.getBean(PlatformResourceContentReader.class);

      assertTrue(read(FILE_TOKEN).contains("1|blob-content"));
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> {
                assertTrue(read(FILE_TOKEN).contains("1|blob-content"));
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              });
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement
  static class TransactionConfiguration {}

  /** 测试意图：读取预算由入口传入并在各阶段复用同一对象，资源查询耗时计入同一预算。 */
  @Test
  void passesSameDeadlineAndMeasuresAuthCost() {
    ReadDeadline entryDeadline = ReadDeadline.after(Duration.ofSeconds(60));
    // Blob metadata lookup is part of the same read deadline.
    when(blobManager.getBlob(BLOB_ID))
        .thenAnswer(
            invocation -> {
              sleepQuietly(300L);
              return activeBlob();
            });
    when(blobs.withBlobStream(eq(BLOB_ID), eq(entryDeadline), any()))
        .thenAnswer(
            invocation -> {
              ReadDeadline deadline = invocation.getArgument(1);
              assertSame(entryDeadline, deadline, "必须原样传递同一个 deadline 对象");
              assertTrue(
                  deadline.remaining().compareTo(Duration.ofMillis(59_900L)) <= 0,
                  "截止时间必须覆盖文件凭据与元数据查询耗时，实际剩余 " + deadline.remaining());
              return "1|blob-content";
            });

    assertTrue(read(FILE_TOKEN, entryDeadline).contains("1|blob-content"));
  }

  /** 测试意图：超时与取消以可区分消息对外表达，不能退化成通用读取失败。 */
  @Test
  void mapsTimeoutAndInterruptFailures() {
    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenThrow(new StorageReadTimeoutException("blob read timed out: " + BLOB_ID));
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("resource read timed out"));

    when(blobs.withBlobStream(eq(BLOB_ID), any(), any()))
        .thenThrow(new StorageReadInterruptedException("blob read interrupted: " + BLOB_ID));
    assertTrue(
        assertThrows(PlatformReadException.class, () -> read(FILE_TOKEN))
            .getMessage()
            .contains("resource read interrupted"));
  }

  private static StorageBlob activeBlob() {
    StorageBlob blob = new StorageBlob();
    blob.setId(BLOB_ID);
    blob.setMediaType("text/plain");
    blob.setSizeBytes(12L);
    blob.setSha256("a".repeat(64));
    blob.setRefCount(1);
    return blob;
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private String read(UUID fileToken) {
    return read(fileToken, ReadDeadline.after(Duration.ofSeconds(60)));
  }

  private String read(UUID fileToken, ReadDeadline deadline) {
    PlatformResourceContentReader.ResourceRead result =
        reader.readResource(
            TurnMediaCapabilities.NONE, fileToken, null, null, null, "resource", deadline);
    return switch (result) {
      case PlatformResourceContentReader.ResourceRead.Text text -> text.text();
      case PlatformResourceContentReader.ResourceRead.Media media -> throw new AssertionError(
          "expected text result but got media");
    };
  }
}
