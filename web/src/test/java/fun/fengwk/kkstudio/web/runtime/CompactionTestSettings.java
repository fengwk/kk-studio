package fun.fengwk.kkstudio.web.runtime;

import org.springframework.beans.BeanUtils;

import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

/** Sets a small recent-token budget through the production settings and snapshot path. */
final class CompactionTestSettings {
  private CompactionTestSettings() {}

  static void setKeepRecent(SystemSettingsService settings) {
    var current = settings.get();
    var update = new SystemSettingsUpdateDTO();
    BeanUtils.copyProperties(current, update);
    update.setExpectedVersion(current.getVersion());
    update.getAiRuntime().setCompactionKeepRecentTokens(5_000);
    settings.update(update);
  }
}
