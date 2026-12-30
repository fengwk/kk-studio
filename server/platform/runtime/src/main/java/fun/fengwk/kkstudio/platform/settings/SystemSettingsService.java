package fun.fengwk.kkstudio.platform.settings;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.util.Map;
import java.util.Objects;

/**
 * 单行 system settings 的 CAS 读写；数据库行是权威，服务只在读回时严格解码并校验。
 *
 * <p>写事务读回权威记录，在 {@code afterCommit} 中按版本更新 {@link SystemSettingsSnapshot}。回滚不更新快照。
 */
@Service
public class SystemSettingsService {

  private static final String RESOURCE = "system_settings";

  private final SystemSettingsRepository systemSettingsRepository;
  private final SystemSettingsCodec systemSettingsCodec;
  private final SystemSettingsSnapshot snapshot;

  public SystemSettingsService(
      SystemSettingsRepository systemSettingsRepository,
      SystemSettingsCodec systemSettingsCodec,
      SystemSettingsSnapshot snapshot) {
    this.systemSettingsRepository = Objects.requireNonNull(systemSettingsRepository, "repository");
    this.systemSettingsCodec = Objects.requireNonNull(systemSettingsCodec, "codec");
    this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
  }

  /** 读取当前聚合（含版本与时戳）。 */
  public SystemSettingsDTO get() {
    return toDto(requireRecord());
  }

  /** 以 {@code expectedVersion} CAS 整体替换聚合；版本竞争抛领域异常。 */
  @Transactional
  public SystemSettingsDTO update(SystemSettingsUpdateDTO updateDTO) {
    Long expected = updateDTO == null ? null : updateDTO.getExpectedVersion();
    if (expected == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    SystemSettings settings;
    try {
      settings = systemSettingsCodec.fromDto(updateDTO);
    } catch (IllegalArgumentException error) {
      String message = error.getMessage();
      int separator = message == null ? -1 : message.indexOf(' ');
      if (separator > 0 && message.substring(0, separator).contains(".")) {
        String field = message.substring(0, separator);
        if (field.startsWith("tool.permission.")) {
          field = "tool.permission";
        }
        throw DomainException.validationFields(RESOURCE, message, Map.of(field, message));
      }
      throw DomainException.validation(RESOURCE, message, error);
    }

    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "System settings update requires transaction synchronization");
    }
    boolean matched = systemSettingsRepository.update(settings, expected);
    SystemSettingsRepository.SystemSettingsRecord updated = requireRecord();
    if (!matched) {
      throw DomainException.versionConflict(RESOURCE, expected, updated.version());
    }
    if (updated.version() == expected) {
      return toDto(updated);
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            snapshot.replaceIfNotOlder(updated);
          }
        });
    return toDto(updated);
  }

  private SystemSettingsRepository.SystemSettingsRecord requireRecord() {
    SystemSettingsRepository.SystemSettingsRecord record = systemSettingsRepository.get();
    if (record == null) {
      throw DomainException.notFound(RESOURCE, "system settings row is missing");
    }
    return record;
  }

  private SystemSettingsDTO toDto(SystemSettingsRepository.SystemSettingsRecord record) {
    SystemSettingsDTO dto =
        systemSettingsCodec.toSections(record.settings(), new SystemSettingsDTO());
    dto.setVersion(record.version());
    dto.setCreatedAt(record.createdAt());
    dto.setUpdatedAt(record.updatedAt());
    return dto;
  }
}
