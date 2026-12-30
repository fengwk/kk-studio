package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.catalog.SkillLibraryService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalConfirmationDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.StorageIntegrationSupport;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** 技能保存按数据库 Blob 顺序一次锁定全部引用，删除技能不会与并发消费者形成相反锁序。 */
@Import(SkillBlobLockOrderIntegrationTest.Fixtures.class)
class SkillBlobLockOrderIntegrationTest extends PostgresSpringTestSupport {

  private static final String REPOSITORY = "https://git.example.com/team/order.git";
  private static final String COMMIT = "1".repeat(40);

  @Autowired private SkillLibraryService service;
  @Autowired private FixtureSkillSource source;
  @Autowired private StorageBlobManager blobs;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @MockitoBean private StorageMaintenance maintenance;

  @Test
  void removingSkillsLocksAllBlobsInDatabaseOrderBeforeReleasing() throws Exception {
    Long owner = StorageIntegrationSupport.createOwner(jdbc);
    Candidate[] skills =
        IntStream.range(0, 16)
            .mapToObj(
                i ->
                    new Candidate(
                        "p" + i, "n" + i, "d", ("body" + i).getBytes(StandardCharsets.UTF_8)))
            .toArray(Candidate[]::new);
    source.publish(REPOSITORY, COMMIT, skills);
    var repository =
        service
            .save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    null,
                    REPOSITORY,
                    null,
                    null,
                    COMMIT,
                    null,
                    IntStream.range(0, 16).mapToObj(i -> "p" + i).toList(),
                    null))
            .orElseThrow();
    List<Long> ordered =
        jdbc.queryForList("select blob_id from skill order by blob_id", Long.class);
    Long low = ordered.getFirst();
    Long high = ordered.getLast();
    assertThat(ordered).hasSize(16).doesNotHaveDuplicates();
    assertThat(low).isPositive();
    assertThat(high).isGreaterThan(low);

    var held = new CompletableFuture<Integer>();
    var batchPid = new CompletableFuture<Integer>();
    var removalPid = new CompletableFuture<Integer>();
    CountDownLatch release = new CountDownLatch(1);
    var tx = new TransactionTemplate(transactionManager);
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      Future<?> holder =
          pool.submit(
              () ->
                  tx.executeWithoutResult(
                      status -> {
                        blobs.lockBlobs(List.of(low));
                        held.complete(backend());
                        await(release);
                      }));
      int holderPid = held.get(10, TimeUnit.SECONDS);
      Future<?> batch =
          pool.submit(
              () ->
                  tx.executeWithoutResult(
                      status -> {
                        batchPid.complete(backend());
                        blobs.lockBlobs(List.of(high, low));
                      }));
      int batchBackend = batchPid.get(10, TimeUnit.SECONDS);
      awaitBlocked(batchBackend, holderPid);
      List<SkillRemovalConfirmationDTO> removals =
          repository.skills().stream()
              .map(skill -> new SkillRemovalConfirmationDTO(skill.id(), List.of()))
              .toList();
      Future<?> removal =
          pool.submit(
              () ->
                  tx.execute(
                      status -> {
                        removalPid.complete(backend());
                        return service.save(
                            owner,
                            new SkillRepositorySaveRequestDTO(
                                repository.id(),
                                null,
                                null,
                                null,
                                null,
                                repository.version(),
                                List.of(),
                                removals));
                      }));
      awaitBlocked(removalPid.get(10, TimeUnit.SECONDS), batchBackend);
      release.countDown();
      await(holder);
      await(batch);
      await(removal);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private int backend() {
    return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
  }

  private void awaitBlocked(int waiter, int blocker) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!jdbc.queryForObject(
        "select ? = any(pg_blocking_pids(?))", Boolean.class, blocker, waiter)) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      Thread.onSpinWait();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for transaction release");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while waiting for transaction release", interrupted);
    }
  }

  private static <T> T await(Future<T> future) throws Exception {
    try {
      return future.get(30, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      throw new AssertionError(
          "concurrent skill save failed: "
              + (cause == null ? failure.toString() : cause.toString()),
          cause == null ? failure : cause);
    }
  }

  @TestConfiguration
  static class Fixtures {
    @Bean
    @Primary
    FixtureSkillSource tempSkillSource() {
      return new FixtureSkillSource();
    }
  }
}
