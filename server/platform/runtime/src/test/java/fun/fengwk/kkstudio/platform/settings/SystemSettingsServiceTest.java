package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** System settings service 的条件更新竞争、单行缺失语义与 live 快照 afterCommit/rollback 契约。 */
class SystemSettingsServiceTest {

  private static final Instant CREATED_AT = Instant.parse("2026-08-01T00:00:00Z");
  private static final Instant UPDATED_AT = Instant.parse("2026-08-01T00:00:01Z");

  /** 与默认聚合可区分的非默认权威聚合（version=1 行的内容）。 */
  private static final SystemSettings UPDATED_SETTINGS =
      new SystemSettings(
          SystemSettingsTestFixture.TOOL,
          new SystemSettings.AiRuntime(
              9,
              SystemSettingsTestFixture.AI_RUNTIME.retryBackoffStrategy(),
              SystemSettingsTestFixture.AI_RUNTIME.retryBaseDelayMillis(),
              SystemSettingsTestFixture.AI_RUNTIME.retryMaxDelayMillis(),
              SystemSettingsTestFixture.AI_RUNTIME.compactionKeepRecentTokens(),
              SystemSettingsTestFixture.AI_RUNTIME.subagentMaxDepth(),
              SystemSettingsTestFixture.AI_RUNTIME.subagentMaxConcurrency(),
              SystemSettingsTestFixture.AI_RUNTIME.subagentMaxTotalConcurrency(),
              SystemSettingsTestFixture.AI_RUNTIME.jobWaitReminderMinutes(),
              SystemSettingsTestFixture.AI_RUNTIME.modelHttpRetryStatusCodes()),
          SystemSettingsTestFixture.ENVIRONMENT,
          SystemSettingsTestFixture.BACKEND_NETWORK,
          SystemSettingsTestFixture.STORAGE_MEDIA,
          SystemSettingsTestFixture.MUX,
          SystemSettingsTestFixture.ADVANCED);

  private final SystemSettingsCodec codec = new SystemSettingsCodec();
  private final SystemSettingsRepository repository = mock(SystemSettingsRepository.class);
  private final SystemSettingsSnapshot snapshot =
      SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT);
  private final SystemSettingsService service =
      new SystemSettingsService(repository, codec, snapshot);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  /** CAS 败给并发写入时，409 必须携带重新读取到的当前版本。 */
  @Test
  void updateReportsRereadVersionWhenConditionalCasLoses() {
    when(repository.get()).thenReturn(record(1));
    when(repository.update(SystemSettingsTestFixture.DEFAULT, 0)).thenReturn(false);
    TransactionSynchronizationManager.initSynchronization();

    DomainException error = assertThrows(DomainException.class, () -> service.update(update(0L)));

    assertEquals(DomainErrorCode.VERSION_CONFLICT, error.code());
    assertEquals(0L, error.expectedVersion());
    assertEquals(1L, error.actualVersion());
    verify(repository).update(SystemSettingsTestFixture.DEFAULT, 0);
  }

  /** 条件更新失败后单行同时消失时，服务必须返回资源缺失而不是伪造版本冲突。 */
  @Test
  void updateReportsMissingRowWhenConditionalCasLoses() {
    when(repository.get()).thenReturn(null);
    when(repository.update(SystemSettingsTestFixture.DEFAULT, 0)).thenReturn(false);
    TransactionSynchronizationManager.initSynchronization();

    DomainException error = assertThrows(DomainException.class, () -> service.update(update(0L)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
  }

  /** GET 对 singleton 行缺失保持 fail-closed。 */
  @Test
  void getReportsMissingSingletonRow() {
    when(repository.get()).thenReturn(null);

    DomainException error = assertThrows(DomainException.class, service::get);
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
  }

  /** afterCommit 后才替换 live 快照：事务提交前内存仍为旧值，提交后为回读的权威新值。 */
  @Test
  void replacesLiveSnapshotOnlyAfterCommit() {
    when(repository.get()).thenReturn(record(1));
    when(repository.update(UPDATED_SETTINGS, 0)).thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    SystemSettingsUpdateDTO request = update(0L);
    request.getAiRuntime().setRetryMaxRetries(9);
    service.update(request);
    // 事务尚未提交：内存快照不得提前更新。
    assertEquals(SystemSettingsTestFixture.DEFAULT, snapshot.get());
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    assertEquals(UPDATED_SETTINGS, snapshot.get());
    verify(repository).get();
  }

  /** 事务回滚（只走 afterCompletion 且未提交）绝不更新内存快照。 */
  @Test
  void rollbackNeverUpdatesLiveSnapshot() {
    when(repository.get()).thenReturn(record(1));
    when(repository.update(UPDATED_SETTINGS, 0)).thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    SystemSettingsUpdateDTO request = update(0L);
    request.getAiRuntime().setRetryMaxRetries(9);
    service.update(request);
    // 模拟回滚：只触发 afterCompletion(STATUS_ROLLED_BACK)，不触发 afterCommit。
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(
            synchronization ->
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    assertEquals(SystemSettingsTestFixture.DEFAULT, snapshot.get());
  }

  @Test
  void rejectsWriteWithoutTransactionSynchronization() {
    assertThrows(IllegalStateException.class, () -> service.update(update(0L)));

    verify(repository, never()).update(any(), anyLong());
    assertEquals(SystemSettingsTestFixture.DEFAULT, snapshot.get());
  }

  private SystemSettingsUpdateDTO update(Long expectedVersion) {
    SystemSettingsSectionsDTO sections =
        codec.toSections(SystemSettingsTestFixture.DEFAULT, new SystemSettingsSectionsDTO());
    return update(sections, expectedVersion);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, Integer.MAX_VALUE + 1L, Long.MAX_VALUE})
  void invalidUploadTtlFailsBeforeRepositoryAccess(long seconds) {
    SystemSettingsUpdateDTO request = update(0L);
    request.getStorageMedia().setUploadExpiresSeconds(seconds);
    when(repository.get()).thenReturn(record(1));
    when(repository.update(any(), anyLong())).thenReturn(true);
    TransactionSynchronizationManager.initSynchronization();
    DomainException error = assertThrows(DomainException.class, () -> service.update(request));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    verifyNoInteractions(repository);
  }

  @ParameterizedTest
  @NullAndEmptySource
  void blankToolPatternIsReportedOnPermissionEditorBeforeSaving(String pattern) {
    SystemSettingsUpdateDTO request = update(0L);
    request.getTool().getPermission().get("shell").getFirst().setPattern(pattern);
    DomainException error = assertThrows(DomainException.class, () -> service.update(request));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals(
        Map.of("tool.permission", "tool.permission.shell pattern is required"), error.errors());
    verifyNoInteractions(repository);
  }

  @Test
  void maximumUploadTtlIsAccepted() {
    SystemSettingsUpdateDTO request = update(0L);
    request.getStorageMedia().setUploadExpiresSeconds((long) Integer.MAX_VALUE);
    assertEquals(Integer.MAX_VALUE, codec.fromDto(request).storageMedia().uploadExpiresSeconds());
  }

  /** 非法代理在任何仓库读写之前拒绝，快照保持原值，异常不回显凭据。 */
  @Test
  void invalidProxyFailsBeforeRepositoryAccess() {
    SystemSettingsUpdateDTO request = update(0L);
    request.getBackendNetwork().setProxyUrl("http://synthetic-user:synthetic-password@proxy:3128");
    DomainException error = assertThrows(DomainException.class, () -> service.update(request));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals("backendNetwork.proxyUrl is invalid", error.getMessage());
    verifyNoInteractions(repository);
    assertEquals(SystemSettingsTestFixture.DEFAULT, snapshot.get());
  }

  /** STUN 地址按 UTF-8 字节限制在 512 字节内，超限在访问仓库前拒绝。 */
  @Test
  void overlongStunUrlIsRejectedBeforeSaving() {
    String url600 = "stun:" + "a.".repeat(297) + "a";
    assertEquals(600, url600.getBytes(StandardCharsets.UTF_8).length);
    when(repository.get()).thenReturn(record(1));
    when(repository.update(any(), anyLong())).thenReturn(true);
    TransactionSynchronizationManager.initSynchronization();
    SystemSettingsUpdateDTO request = update(0L);
    request.getMux().setStunUrls(List.of(url600));

    DomainException error = assertThrows(DomainException.class, () -> service.update(request));

    assertEquals(DomainErrorCode.VALIDATION, error.code());
    verifyNoInteractions(repository);
  }

  /** GET 映射完整聚合及版本，backendNetwork 的可选字段也必须保留。 */
  @Test
  void getIncludesPersistedBackendNetworkSection() {
    SystemSettingsSectionsDTO sections =
        codec.toSections(SystemSettingsTestFixture.DEFAULT, new SystemSettingsSectionsDTO());
    sections.getBackendNetwork().setProxyUrl("http://proxy:3128");
    sections.getBackendNetwork().setNoProxyHosts("");
    SystemSettings settings = codec.fromDto(sections);
    when(repository.get())
        .thenReturn(
            new SystemSettingsRepository.SystemSettingsRecord(settings, 1, CREATED_AT, UPDATED_AT));
    var response = service.get();
    assertEquals(settings, codec.fromDto(response));
    assertEquals(1L, response.getVersion());
    assertEquals(CREATED_AT, response.getCreatedAt());
    assertEquals(UPDATED_AT, response.getUpdatedAt());
  }

  private SystemSettingsUpdateDTO update(SystemSettingsSectionsDTO sections, Long expectedVersion) {
    SystemSettingsUpdateDTO update = new SystemSettingsUpdateDTO();
    update.setExpectedVersion(expectedVersion);
    update.setTool(sections.getTool());
    update.setAiRuntime(sections.getAiRuntime());
    update.setEnvironment(sections.getEnvironment());
    update.setBackendNetwork(sections.getBackendNetwork());
    update.setStorageMedia(sections.getStorageMedia());
    update.setMux(sections.getMux());
    update.setAdvanced(sections.getAdvanced());
    return update;
  }

  private static SystemSettingsRepository.SystemSettingsRecord record(long version) {
    return new SystemSettingsRepository.SystemSettingsRecord(
        version == 1 ? UPDATED_SETTINGS : SystemSettingsTestFixture.DEFAULT,
        version,
        CREATED_AT,
        UPDATED_AT);
  }
}
