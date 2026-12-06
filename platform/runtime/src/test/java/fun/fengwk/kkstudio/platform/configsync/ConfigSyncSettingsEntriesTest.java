package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;

import java.util.LinkedHashMap;
import java.util.Map;

/** Covers the standalone system-settings document contract and protected section boundary. */
class ConfigSyncSettingsEntriesTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncSettingsEntries entries = new ConfigSyncSettingsEntries(yaml);
  private final SystemSettingsCodec codec = new SystemSettingsCodec();

  // A correctly versioned document converts every portable setting section to its typed DTO.
  @Test
  void parsesPortableSettingsDocument() {
    SystemSettingsSectionsDTO expected = portableSections();
    expected.setBackendNetwork(null);

    SystemSettingsSectionsDTO actual = entries.parseSettings(documentYaml());

    assertEquals(expected, actual);
    assertNull(actual.getBackendNetwork());
  }

  // Unknown format/root keys, non-object settings, and protected outbound settings are rejected.
  @Test
  void rejectsUnsupportedOrProtectedDocuments() {
    Map<String, Object> wrongFormat = document();
    wrongFormat.put("format", "other");
    assertThrows(DomainException.class, () -> entries.parseSettings(yaml.dump(wrongFormat)));

    Map<String, Object> extraRootKey = document();
    extraRootKey.put("future", true);
    assertThrows(DomainException.class, () -> entries.parseSettings(yaml.dump(extraRootKey)));

    Map<String, Object> nonObjectSettings = document();
    nonObjectSettings.put("settings", "not-an-object");
    assertThrows(DomainException.class, () -> entries.parseSettings(yaml.dump(nonObjectSettings)));

    Map<String, Object> protectedSettings = new LinkedHashMap<>(portableSettingsMap());
    protectedSettings.put("backendNetwork", Map.of());
    Map<String, Object> protectedDocument = document();
    protectedDocument.put("settings", protectedSettings);
    assertThrows(DomainException.class, () -> entries.parseSettings(yaml.dump(protectedDocument)));
  }

  // The YAML parser's validation remains the boundary for malformed source text.
  @Test
  void rejectsMalformedYaml() {
    assertThrows(DomainException.class, () -> entries.parseSettings(" "));
  }

  private String documentYaml() {
    return yaml.dump(document());
  }

  private Map<String, Object> document() {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", ConfigSyncSettingsEntries.FORMAT);
    document.put("settings", portableSettingsMap());
    return document;
  }

  private Map<String, Object> portableSettingsMap() {
    Map<String, Object> settings = yaml.toMap(portableSections(), "settings");
    settings.remove("backendNetwork");
    return settings;
  }

  private SystemSettingsSectionsDTO portableSections() {
    return codec.toSections(SystemSettingsTestFixture.DEFAULT, new SystemSettingsSectionsDTO());
  }
}
