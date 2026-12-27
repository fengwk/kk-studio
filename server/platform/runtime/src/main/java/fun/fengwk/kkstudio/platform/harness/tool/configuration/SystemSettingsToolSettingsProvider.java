package fun.fengwk.kkstudio.platform.harness.tool.configuration;

import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettings;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.util.Objects;

/**
 * 基于 {@link SystemSettingsSnapshot} 的 {@link ToolSettingsProvider}。
 *
 * <p>每次预检都读取当前快照。仅当工具设置仍是同一实例时复用规则及其编译结果，不保留历次配置。
 */
public final class SystemSettingsToolSettingsProvider implements ToolSettingsProvider {

  private final SystemSettingsSnapshot systemSettingsSnapshot;
  private volatile Snapshot cached;

  private record Snapshot(SystemSettings.Tool source, ToolSettings settings) {}

  public SystemSettingsToolSettingsProvider(SystemSettingsSnapshot systemSettingsSnapshot) {
    this.systemSettingsSnapshot =
        Objects.requireNonNull(systemSettingsSnapshot, "systemSettingsSnapshot");
  }

  @Override
  public ToolSettings get() {
    SystemSettings.Tool tool = systemSettingsSnapshot.get().tool();
    Snapshot snapshot = cached;
    if (snapshot == null || snapshot.source() != tool) {
      snapshot = new Snapshot(tool, new ToolSettings(tool.permission()));
      cached = snapshot;
    }
    return snapshot.settings();
  }
}
