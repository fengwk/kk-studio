package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.http.ConfigSyncSystemSettingsController;

class ConfigSyncSystemSettingsControllerTest {

  // Non-admin requests must produce a forbidden domain error without reading or writing settings.
  @Test
  void rejectsNonAdminExportAndImport() {
    var service = mock(ConfigSyncSystemSettingsSync.class);
    var controller = new ConfigSyncSystemSettingsController(service);
    var user = new StudioPrincipal(ConfigSyncFixtures.OWNER_USER_ID, "user", StudioRole.USER);

    var exportError = assertThrows(DomainException.class, () -> controller.export(user));
    assertEquals(DomainErrorCode.FORBIDDEN, exportError.code());
    assertEquals("ADMIN_REQUIRED", exportError.reason());
    var importError =
        assertThrows(
            DomainException.class,
            () -> controller.importYaml(new ConfigSyncSystemSettingsImportRequestDTO(), user));
    assertEquals(DomainErrorCode.FORBIDDEN, importError.code());
    assertEquals("ADMIN_REQUIRED", importError.reason());
    verifyNoInteractions(service);
  }
}
