package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportResultDTO;
import fun.fengwk.kkstudio.platform.configsync.http.ConfigSyncSystemSettingsController;

class ConfigSyncSystemSettingsControllerTest {

  @Test
  void forwardsPrincipalAndYamlWithoutDecidingAccess() {
    var service = mock(ConfigSyncSystemSettingsSync.class);
    var controller = new ConfigSyncSystemSettingsController(service);
    var user = new StudioPrincipal(ConfigSyncFixtures.OWNER_USER_ID, StudioRole.USER);
    var request = new ConfigSyncSystemSettingsImportRequestDTO();
    request.setYaml("settings: {}\n");
    var exported = new ConfigSyncExportDTO(request.getYaml());
    var imported = new ConfigSyncSystemSettingsImportResultDTO(8L);
    when(service.exportYaml(user)).thenReturn(exported);
    when(service.importYaml(user, request.getYaml())).thenReturn(imported);

    assertSame(exported, controller.export(user));
    assertSame(imported, controller.importYaml(request, user));
  }
}
