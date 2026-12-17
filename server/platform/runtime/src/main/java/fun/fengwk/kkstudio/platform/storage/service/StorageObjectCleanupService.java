package fun.fengwk.kkstudio.platform.storage.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import fun.fengwk.kkstudio.platform.storage.configuration.StorageMaintenanceProperties;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository.ClaimedCleanup;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 对象物理删除的耐久墓碑登记与有界退休清扫。
 *
 * <p>凡是「对象 key 的最后一个数据库事实即将消失」的路径，都必须在同一事务内显式给出该 key 的最晚可退休时刻 {@code retire_after}（全部可能写入路径的硬截止 +
 * 时钟与在途请求余量）再入队。重复入队对 {@code retire_after} 取较大值并推进 {@code next_attempt_at}。调用方不得为仍被任何 ACTIVE
 * 行引用的对象登记清理。
 *
 * <p>清扫永远在数据库事务外执行 S3 DELETE：
 *
 * <ul>
 *   <li>删除失败：保留墓碑并改到短重试退避，绝不删除墓碑行；
 *   <li>删除成功且认领时刻早于 {@code retire_after}：保留墓碑并在不晚于 {@code retire_after} 的下次清扫再次确认删除；
 *   <li>删除成功且认领时刻已达到或超过 {@code retire_after}（因此本次 S3 DELETE 严格发生在硬截止之后）：按 {@code retire_after <=
 *       claimedRetireAfter} 条件删除墓碑行，防止并发重新入队推迟截止时误删。
 * </ul>
 *
 * @author fengwk
 */
@Slf4j
public class StorageObjectCleanupService {

  /** 单次清扫最多认领的到期记录数；后台维护据此判断是否已排空。 */
  public static final int MAX_CLEANUP_BATCH = 16;

  private final StorageObjectCleanupRepository cleanupRepository;
  private final S3StorageService s3StorageService;
  private final long cleanupIntervalMillis;
  private final long retryDelayMillis;

  public StorageObjectCleanupService(
      StorageObjectCleanupRepository cleanupRepository,
      S3StorageService s3StorageService,
      StorageMaintenanceProperties maintenanceProperties) {
    this.cleanupRepository =
        Objects.requireNonNull(cleanupRepository, "cleanupRepository must not be null");
    this.s3StorageService =
        Objects.requireNonNull(s3StorageService, "s3StorageService must not be null");
    Objects.requireNonNull(maintenanceProperties, "maintenanceProperties must not be null");
    this.cleanupIntervalMillis =
        toPositiveDelayMillis(
            maintenanceProperties.getObjectCleanupInterval(), "objectCleanupInterval");
    this.retryDelayMillis =
        toPositiveDelayMillis(
            maintenanceProperties.getObjectCleanupRetryDelay(), "objectCleanupRetryDelay");
  }

  /**
   * 幂等登记一个不可再绑定的对象 key 及其绝对 UTC 退休边界；必须与「移除该 key 最后一个数据库事实」的变更处于同一事务，回滚时登记一并撤销。
   *
   * @param objectKey 由 {@link fun.fengwk.kkstudio.platform.storage.StorageObjectKeys} 推导的确定性对象 key
   * @param retireAfter 允许在确认删除成功后退休该墓碑的最早 UTC 时刻（硬写入截止 + 余量）
   */
  public void enqueue(String objectKey, Instant retireAfter) {
    validateEnqueuePreconditions(objectKey);
    Objects.requireNonNull(retireAfter, "retireAfter must not be null");
    cleanupRepository.upsert(objectKey, retireAfter);
  }

  /**
   * 幂等登记一个不可再绑定的对象 key，并以数据库当前时间加 {@code retireAfterDelay} 计算 {@code retire_after}；必须与「移除该 key
   * 最后一个数据库事实」的变更处于同一事务，避免 JVM 时钟偏移把服务端写入截止推到过去。
   *
   * @param objectKey 由 {@link fun.fengwk.kkstudio.platform.storage.StorageObjectKeys} 推导的确定性对象 key
   * @param retireAfterDelay 非负延后时长（服务端写入硬截止 + 余量）
   */
  public void enqueueAfterDelay(String objectKey, Duration retireAfterDelay) {
    validateEnqueuePreconditions(objectKey);
    long delayMillis = toNonNegativeDelayMillis(retireAfterDelay, "retireAfterDelay");
    cleanupRepository.upsertAfterDelay(objectKey, delayMillis);
  }

  /**
   * 认领一批到期墓碑并在事务外幂等删除对应对象：到期判定、退休资格判定与下次尝试时间全部基于数据库时钟。 删除失败保留墓碑并短退避；删除成功且认领时刻已达到或超过 {@code
   * retire_after} 时以 CAS 条件移除墓碑行。返回本次认领的记录数。
   *
   * <p>该方法必须在事务外调用：对象删除是 S3 I/O，不得在数据库事务内执行。
   */
  public int sweepOnce() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "storage object cleanup sweep must run outside a transaction; object deletion is S3 I/O");
    }
    List<ClaimedCleanup> claimed =
        cleanupRepository.claimDue(MAX_CLEANUP_BATCH, cleanupIntervalMillis, retryDelayMillis);
    for (ClaimedCleanup entry : claimed) {
      deleteAndSettle(entry);
    }
    return claimed.size();
  }

  private void validateEnqueuePreconditions(String objectKey) {
    Assert.hasText(objectKey, "objectKey must not be blank");
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "storage object cleanup enqueue requires an active transaction so the record commits"
              + " with the fact it protects");
    }
  }

  /** 删除单个已认领的对象：失败短退避、未到退休时刻保留墓碑、到点确认删除成功后 CAS 移除墓碑行。 */
  private void deleteAndSettle(ClaimedCleanup claimed) {
    try {
      s3StorageService.deleteObjectIfExists(claimed.key());
    } catch (RuntimeException error) {
      // 认领已经把 next_attempt_at 推出，这里再改到短重试；即使该更新失败，记录仍会在后续清扫被重试，绝不删除墓碑。
      log.warn("storage object cleanup failed for key {}", claimed.key());
      try {
        cleanupRepository.reschedule(claimed.key(), retryDelayMillis);
      } catch (RuntimeException rescheduleError) {
        log.warn("storage object cleanup reschedule failed for key {}", claimed.key());
      }
      return;
    }
    if (!claimed.retireEligible()) {
      return;
    }
    // 认领时刻已在数据库侧确认 >= retire_after，随后才执行了上面的 S3 DELETE；仅当并发入队未推迟 retire_after 时删除墓碑。
    try {
      cleanupRepository.retireIfUnchanged(claimed.key(), claimed.retireAfter());
    } catch (RuntimeException retireError) {
      log.warn("storage object cleanup retire failed for key {}", claimed.key());
    }
  }

  /** 把正配置时长换算成 SQL 安全参数：必须为正、至少 1 毫秒且 {@link Duration#toMillis()} 不溢出。 */
  private static long toPositiveDelayMillis(Duration value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    long millis;
    try {
      millis = value.toMillis();
    } catch (ArithmeticException error) {
      throw new IllegalArgumentException(name + " is too large", error);
    }
    if (millis <= 0L) {
      throw new IllegalArgumentException(name + " must be at least 1 millisecond");
    }
    return millis;
  }

  /** 把非负退休延后时长换算成毫秒：拒绝负值、亚毫秒非零值及溢出。 */
  private static long toNonNegativeDelayMillis(Duration value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isNegative()) {
      throw new IllegalArgumentException(name + " must not be negative");
    }
    if (value.isZero()) {
      return 0L;
    }
    long millis;
    try {
      millis = value.toMillis();
    } catch (ArithmeticException error) {
      throw new IllegalArgumentException(name + " is too large", error);
    }
    if (millis <= 0L) {
      throw new IllegalArgumentException(name + " must be zero or at least 1 millisecond");
    }
    return millis;
  }
}
