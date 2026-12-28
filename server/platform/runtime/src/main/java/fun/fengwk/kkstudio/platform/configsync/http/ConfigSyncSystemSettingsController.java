package fun.fengwk.kkstudio.platform.configsync.http;

import lombok.AllArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncSystemSettingsSync;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportResultDTO;

/** ADMIN-only standalone system-settings synchronization boundary. */
@AllArgsConstructor
@RequestMapping("/api/platform/config-sync/system-settings")
@RestController
public class ConfigSyncSystemSettingsController {

  private final ConfigSyncSystemSettingsSync systemSettingsSync;

  @PostMapping("/export")
  public ConfigSyncExportDTO export(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    requireAdmin(principal);
    return systemSettingsSync.exportYaml();
  }

  @PostMapping("/import")
  public ConfigSyncSystemSettingsImportResultDTO importYaml(
      @RequestBody ConfigSyncSystemSettingsImportRequestDTO request,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    requireAdmin(principal);
    return systemSettingsSync.importYaml(request == null ? null : request.getYaml());
  }

  private static void requireAdmin(StudioPrincipal principal) {
    if (principal == null || principal.role() != StudioRole.ADMIN) {
      throw DomainException.forbidden("ADMIN_REQUIRED", "administrator access is required");
    }
  }
}
