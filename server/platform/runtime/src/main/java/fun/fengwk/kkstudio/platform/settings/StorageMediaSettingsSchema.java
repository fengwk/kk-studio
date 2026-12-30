package fun.fengwk.kkstudio.platform.settings;

import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.FieldType;

final class StorageMediaSettingsSchema {

  static SystemSettingsSchemaDTO.SectionDTO definition() {
    return storageMediaSection();
  }

  /** 存储与媒体：上传有效期、签名默认值与媒体处理预算。 */
  private static SystemSettingsSchemaDTO.SectionDTO storageMediaSection() {
    return SystemSettingsSchemaDsl.section(
        "storageMedia",
        "settings.tabs.storageMedia",
        "settings.section.storageMedia.description",
        uploadGroup(),
        imageInputGroup(),
        mediaGroup());
  }

  private static SystemSettingsSchemaDTO.GroupDTO uploadGroup() {
    return SystemSettingsSchemaDsl.group(
        "storageMedia.upload",
        "settings.section.storageMedia.upload.title",
        "settings.section.storageMedia.upload.description",
        SystemSettingsSchemaDsl.field(
            "storageMedia.uploadExpiresSeconds",
            "settings.field.storageMedia.uploadExpiresSeconds",
            null,
            FieldType.LONG,
            false,
            1,
            SystemSettings.StorageMedia.MAX_UPLOAD_EXPIRES_SECONDS),
        SystemSettingsSchemaDsl.field(
            "storageMedia.s3PresignDefaultExpiresSeconds",
            "settings.field.storageMedia.s3PresignDefaultExpiresSeconds",
            null,
            FieldType.LONG,
            false,
            1,
            null),
        SystemSettingsSchemaDsl.field(
            "storageMedia.s3PresignMaxExpiresSeconds",
            "settings.field.storageMedia.s3PresignMaxExpiresSeconds",
            null,
            FieldType.LONG,
            false,
            1,
            null));
  }

  private static SystemSettingsSchemaDTO.GroupDTO imageInputGroup() {
    return SystemSettingsSchemaDsl.group(
        "storageMedia.imageInput",
        "settings.section.storageMedia.imageInput.title",
        "settings.section.storageMedia.imageInput.description",
        SystemSettingsSchemaDsl.field(
            "storageMedia.imageTier",
            "settings.field.storageMedia.imageTier",
            "settings.field.storageMedia.imageTier.hint",
            FieldType.ENUM,
            false,
            null,
            null,
            SystemSettingsSchemaDsl.option("720P", "settings.option.imageTier.720p"),
            SystemSettingsSchemaDsl.option("1080P", "settings.option.imageTier.1080p"),
            SystemSettingsSchemaDsl.option("ORIGINAL", "settings.option.imageTier.original")),
        SystemSettingsSchemaDsl.field(
            "storageMedia.maxImagesPerRequest",
            "settings.field.storageMedia.maxImagesPerRequest",
            "settings.field.storageMedia.maxImagesPerRequest.hint",
            FieldType.INTEGER,
            false,
            1,
            null));
  }

  private static SystemSettingsSchemaDTO.GroupDTO mediaGroup() {
    return SystemSettingsSchemaDsl.group(
        "storageMedia.media",
        "settings.section.storageMedia.media.title",
        "settings.section.storageMedia.media.description",
        SystemSettingsSchemaDsl.field(
            "storageMedia.mediaProcessTimeoutMillis",
            "settings.field.storageMedia.mediaProcessTimeoutMillis",
            null,
            FieldType.LONG,
            false,
            1,
            null),
        SystemSettingsSchemaDsl.field(
            "storageMedia.thumbnailMaxDimension",
            "settings.field.storageMedia.thumbnailMaxDimension",
            null,
            FieldType.INTEGER,
            false,
            1,
            null),
        SystemSettingsSchemaDsl.field(
            "storageMedia.thumbnailQuality",
            "settings.field.storageMedia.thumbnailQuality",
            null,
            FieldType.INTEGER,
            false,
            1,
            100));
  }
}
