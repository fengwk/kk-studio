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
import java.util.UUID;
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
    UUID owner = StorageIntegrationSupport.createOwner(jdbc);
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
    List<UUID> ordered =
        jdbc.queryForList("select blob_id from skill order by blob_id", UUID.class);
    UUID low = ordered.getFirst();
    UUID high = ordered.getLast();
    assertThat(low.getMostSignificantBits()).isPositive();
    assertThat(high.getMostSignificantBits()).isNegative();

    CountDownLatch held = new CountDownLatch(1);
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
                        held.countDown();
                        await(release);
                      }));
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      Future<?> batch =
          pool.submit(() -> tx.executeWithoutResult(status -> blobs.lockBlobs(List.of(low, high))));
      awaitLockWaiters(1);
      List<SkillRemovalConfirmationDTO> removals =
          repository.skills().stream()
              .map(skill -> new SkillRemovalConfirmationDTO(skill.id(), List.of()))
              .toList();
      Future<?> removal =
          pool.submit(
              () ->
                  service.save(
                      owner,
                      new SkillRepositorySaveRequestDTO(
                          repository.id(),
                          null,
                          null,
                          null,
                          null,
                          repository.version(),
                          List.of(),
                          removals)));
      awaitLockWaiters(2);
      release.countDown();
      await(holder);
      await(batch);
      await(removal);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private void awaitLockWaiters(int count) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    String sql =
        "select count(*) from pg_stat_activity where datname = current_database()"
            + " and state = 'active' and wait_event_type = 'Lock'";
    while (jdbc.queryForObject(sql, Long.class) < count) {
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
