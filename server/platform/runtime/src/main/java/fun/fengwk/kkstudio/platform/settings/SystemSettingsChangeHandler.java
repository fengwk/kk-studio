package fun.fengwk.kkstudio.platform.settings;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * System settings 变更通知的应用处理器。
 *
 * <p>通知和重连触发权威回读。低频检查只在数据库版本更新时回读完整配置，补齐漏通知和回读失败。
 */
@Slf4j
@Component
public class SystemSettingsChangeHandler {

  private final SystemSettingsRepository repository;
  private final SystemSettingsSnapshot snapshot;

  public SystemSettingsChangeHandler(
      SystemSettingsRepository repository, SystemSettingsSnapshot snapshot) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
  }

  /** 处理一条变更通知；payload 无论为空或畸形都不影响权威回读。 */
  public void onNotification(String payload) {
    refresh("notification");
  }

  /** listener 建连或重连后执行一次完整权威同步。 */
  public void onResync() {
    refresh("resync");
  }

  /** 在监听循环中检查版本，补齐未成功应用的变更。 */
  public void checkVersion() {
    try {
      var version = repository.findVersion();
      if (version.isEmpty()) {
        log.warn("system settings row is missing during version check; snapshot unchanged");
      } else if (version.get() > snapshot.version()) {
        refresh("version check");
      }
    } catch (RuntimeException error) {
      log.warn("cannot check system settings version", error);
    }
  }

  private void refresh(String reason) {
    try {
      SystemSettingsRepository.SystemSettingsRecord record = repository.get();
      if (record == null) {
        log.warn("system settings row is missing after {}; snapshot unchanged", reason);
        return;
      }
      snapshot.replaceIfNotOlder(record);
    } catch (RuntimeException error) {
      log.warn("cannot refresh system settings snapshot after {}", reason, error);
    }
  }
}
