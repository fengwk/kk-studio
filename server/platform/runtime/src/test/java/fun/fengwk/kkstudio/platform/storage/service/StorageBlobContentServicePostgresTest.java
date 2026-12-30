package fun.fengwk.kkstudio.platform.storage.service;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.StorageMaintenanceWakeup;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.media.StallingAbortableInputStream;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class StorageBlobContentServicePostgresTest {

  @Test
  @Timeout(30)
  void interruptedReadReleasesReferenceEvenWhenPoolIsFull() throws Exception {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    var postgres = PostgresSchemaSupport.POSTGRES;
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(postgres.getJdbcUrl());
    config.setUsername(postgres.getUsername());
    config.setPassword(postgres.getPassword());
    config.setMaximumPoolSize(1);
    config.setConnectionTimeout(10_000L);
    try (HikariDataSource pool = new HikariDataSource(config);
        var workers = Executors.newSingleThreadExecutor()) {
      Long blobId = 1L;
      JdbcClient jdbc = JdbcClient.create(pool);
      StorageBlobRepository repository = new StorageBlobRepository(jdbc);
      jdbc.sql(
              "insert into storage_blob(id, sha256, size_bytes, media_type, ref_count) values (?, ?, 2, 'text/plain', 1)")
          .params(blobId, "0".repeat(64))
          .update();
      var transactionManager = new DataSourceTransactionManager(pool);
      var storage = mock(S3StorageService.class);
      var blobManager =
          new StorageBlobManager(
              repository,
              storage,
              mock(S3PresignService.class),
              new StaticListableBeanFactory().getBeanProvider(StorageMaintenanceWakeup.class),
              mock(StorageObjectCleanupService.class),
              Duration.ofSeconds(1),
              Duration.ofSeconds(1),
              transactionManager);
      var content = new StorageBlobContentService(blobManager, storage, transactionManager);
      var body = StallingAbortableInputStream.stallingAfter(1);
      when(storage.readObject(eq(StorageObjectKeys.blobOriginal(blobId)), any()))
          .thenReturn(new S3ObjectStream(body, new S3ObjectMetadata(2, "text/plain")));

      CountDownLatch bodyStarted = new CountDownLatch(1);
      CountDownLatch cancelRead = new CountDownLatch(1);
      Future<StorageReadInterruptedException> result =
          workers.submit(
              () -> {
                StorageReadInterruptedException failure =
                    assertThrows(
                        StorageReadInterruptedException.class,
                        () ->
                            content.withBlobStream(
                                blobId,
                                ReadDeadline.after(Duration.ofSeconds(15)),
                                input -> {
                                  assertEquals('a', readByte(input));
                                  bodyStarted.countDown();
                                  try {
                                    assertTrue(cancelRead.await(5, TimeUnit.SECONDS));
                                  } catch (InterruptedException error) {
                                    throw new AssertionError(error);
                                  }
                                  Thread.currentThread().interrupt();
                                  return readByte(input);
                                }));
                assertTrue(Thread.currentThread().isInterrupted());
                return failure;
              });
      assertTrue(bodyStarted.await(5, TimeUnit.SECONDS));
      // Retain 已提交；占满真实 Hikari 池，防止 release 借用空闲连接掩盖中断问题。
      assertEquals(2L, repository.getById(blobId).getRefCount());
      try (Connection occupied = pool.getConnection()) {
        cancelRead.countDown();
        await()
            .atMost(Duration.ofSeconds(5))
            .until(
                () ->
                    result.isDone()
                        || pool.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);
        assertTrue(body.aborted(), "S3 must be aborted before connection checkout for release");
        assertFalse(body.drainAttempted());
      } finally {
        cancelRead.countDown();
      }
      StorageReadInterruptedException failure = result.get(5, TimeUnit.SECONDS);
      assertEquals(
          1L,
          repository.getById(blobId).getRefCount(),
          () ->
              "release must commit without leaking the retain: "
                  + Arrays.toString(failure.getSuppressed()));
    }
  }

  private static int readByte(InputStream input) {
    try {
      return input.read();
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }
}
