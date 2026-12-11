package fun.fengwk.kkstudio.platform.settings;

import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.FieldType;

final class MuxSettingsSchema {

  private MuxSettingsSchema() {}

  static SystemSettingsSchemaDTO.SectionDTO definition() {
    return SystemSettingsSchemaDsl.section(
        "mux",
        "settings.section.mux.title",
        "settings.section.mux.description",
        SystemSettingsSchemaDsl.group(
            "stun",
            "settings.group.mux.stun.title",
            "settings.group.mux.stun.description",
            SystemSettingsSchemaDsl.field(
                "mux.stunUrls",
                "settings.field.mux.stunUrls",
                null,
                FieldType.TEXT_LIST,
                false,
                null,
                SystemSettings.Mux.MAX_STUN_URLS),
            SystemSettingsSchemaDsl.field(
                "mux.daemonUdpPort",
                "settings.field.mux.daemonUdpPort",
                null,
                FieldType.INTEGER,
                false,
                0,
                65_535)));
  }
}
