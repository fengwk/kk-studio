package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportResultDTO;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Tests standalone settings export/import orchestration without a Spring or database context. */
class ConfigSyncSystemSettingsSyncTest {

  private static final StudioPrincipal ADMIN =
      new StudioPrincipal(ConfigSyncFixtures.OWNER_USER_ID, StudioRole.ADMIN);

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final SystemSettingsCodec codec = new SystemSettingsCodec();
  private final SystemSettingsRepository repository = mock(SystemSettingsRepository.class);
  private final SystemSettingsService service = mock(SystemSettingsService.class);
  private final ConfigSyncSystemSettingsSync sync =
      new ConfigSyncSystemSettingsSync(yaml, codec, repository, service);

  @Test
  void rejectsNonAdminBeforeParsingOrAccessingSettings() {
    assertDenied(new StudioPrincipal(ConfigSyncFixtures.OWNER_USER_ID, StudioRole.USER));
  }

  @Test
  void rejectsMissingPrincipalBeforeParsingOrAccessingSettings() {
    assertDenied(null);
  }

  private void assertDenied(StudioPrincipal principal) {
    var parser = mock(ConfigSyncYaml.class);
    var converter = mock(SystemSettingsCodec.class);
    var guarded = new ConfigSyncSystemSettingsSync(parser, converter, repository, service);

    var exportError = assertThrows(DomainException.class, () -> guarded.exportYaml(principal));
    assertEquals(DomainErrorCode.FORBIDDEN, exportError.code());
    assertEquals("ADMIN_REQUIRED", exportError.reason());
    var importError =
        assertThrows(DomainException.class, () -> guarded.importYaml(principal, "invalid: ["));
    assertEquals(DomainErrorCode.FORBIDDEN, importError.code());
    assertEquals("ADMIN_REQUIRED", importError.reason());
    verifyNoInteractions(parser, converter, repository, service);
  }

  // Export serializes the portable sections and never emits protected outbound-network settings.
  @Test
  void exportsPortableSettingsAndOmitsProtectedNetworkSettings() {
    when(repository.get())
        .thenReturn(
            new SystemSettingsRepository.SystemSettingsRecord(
                SystemSettingsTestFixture.DEFAULT, 7L, Instant.EPOCH, Instant.EPOCH));

    String exportedYaml = sync.exportYaml(ADMIN).getYaml();
    Map<String, Object> document = yaml.parse(exportedYaml);
    Map<?, ?> settings = (Map<?, ?>) document.get("settings");

    assertEquals(ConfigSyncSettingsEntries.FORMAT, document.get("format"));
    assertTrue(settings.containsKey("tool"));
    assertTrue(settings.containsKey("advanced"));
    assertFalse(settings.containsKey("backendNetwork"));
    verify(repository).get();
  }

  // A missing settings row is reported before conversion or serialization starts.
  @Test
  void exportRejectsMissingSettingsRow() {
    when(repository.get()).thenReturn(null);

    assertThrows(DomainException.class, () -> sync.exportYaml(ADMIN));
    verify(service, never()).get();
  }

  // Import preserves live protected settings and applies portable values with the live CAS version.
  @Test
  void importsPortableSectionsUsingCurrentBackendNetworkAndVersion() {
    SystemSettingsDTO live = new SystemSettingsDTO();
    codec.toSections(SystemSettingsTestFixture.DEFAULT, live);
    live.setVersion(7L);
    when(service.get()).thenReturn(live);
    SystemSettingsDTO updated = new SystemSettingsDTO();
    updated.setVersion(8L);
    when(service.update(any(SystemSettingsUpdateDTO.class))).thenReturn(updated);

    ConfigSyncSystemSettingsImportResultDTO result = sync.importYaml(ADMIN, portableYaml());

    ArgumentCaptor<SystemSettingsUpdateDTO> updateCaptor =
        ArgumentCaptor.forClass(SystemSettingsUpdateDTO.class);
    verify(service).update(updateCaptor.capture());
    SystemSettingsUpdateDTO update = updateCaptor.getValue();
    assertEquals(7L, update.getExpectedVersion());
    assertEquals(live.getBackendNetwork(), update.getBackendNetwork());
    assertEquals(24, update.getTool().getMaxOutputMib());
    assertEquals(live.getAiRuntime(), update.getAiRuntime());
    assertEquals(live.getEnvironment(), update.getEnvironment());
    assertEquals(live.getStorageMedia(), update.getStorageMedia());
    assertEquals(live.getMux(), update.getMux());
    assertEquals(live.getAdvanced(), update.getAdvanced());
    assertEquals(8L, result.getVersion());
  }

  // Invalid or protected YAML fails before reading or mutating live system settings.
  @Test
  void importRejectsInvalidAndProtectedDocumentsBeforeServiceCalls() {
    assertThrows(
        DomainException.class, () -> sync.importYaml(ADMIN, "format: wrong\nsettings: {}\n"));

    Map<String, Object> settings = new LinkedHashMap<>(portableSettingsMap());
    settings.put("backendNetwork", Map.of());
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", ConfigSyncSettingsEntries.FORMAT);
    document.put("settings", settings);
    assertThrows(DomainException.class, () -> sync.importYaml(ADMIN, yaml.dump(document)));
    verify(service, never()).get();
    verify(service, never()).update(any(SystemSettingsUpdateDTO.class));
  }

  private String portableYaml() {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", ConfigSyncSettingsEntries.FORMAT);
    document.put("settings", portableSettingsMap());
    return yaml.dump(document);
  }

  private Map<String, Object> portableSettingsMap() {
    SystemSettingsSectionsDTO sections =
        codec.toSections(SystemSettingsTestFixture.DEFAULT, new SystemSettingsSectionsDTO());
    sections.getTool().setMaxOutputMib(24);
    Map<String, Object> settings = yaml.toMap(sections, "settings");
    settings.remove("backendNetwork");
    return settings;
  }
}
