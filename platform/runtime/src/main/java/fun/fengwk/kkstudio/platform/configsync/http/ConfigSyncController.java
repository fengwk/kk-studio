package fun.fengwk.kkstudio.platform.configsync.http;

import lombok.AllArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncService;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportResultDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncInventoryDTO;

/** 配置同步 HTTP 边界；Studio 的 API 响应统一禁止缓存。 */
@AllArgsConstructor
@RequestMapping("/api/platform/config-sync")
@RestController
public class ConfigSyncController {

  private final ConfigSyncService configSyncService;

  @GetMapping
  public ConfigSyncInventoryDTO inventory(StudioPrincipal principal) {
    return configSyncService.inventory(principal.userId());
  }

  @PostMapping("/export")
  public ConfigSyncExportDTO export(
      StudioPrincipal principal, @RequestBody ConfigSyncExportRequestDTO request) {
    return configSyncService.export(principal.userId(), request);
  }

  @PostMapping("/check-import")
  public ConfigSyncImportCheckDTO checkImport(
      StudioPrincipal principal, @RequestBody ConfigSyncImportCheckRequestDTO request) {
    return configSyncService.checkImport(principal.userId(), request);
  }

  @PostMapping("/import")
  public ConfigSyncImportResultDTO importYaml(
      StudioPrincipal principal, @RequestBody ConfigSyncImportRequestDTO request) {
    return configSyncService.importYaml(principal.userId(), request);
  }
}
