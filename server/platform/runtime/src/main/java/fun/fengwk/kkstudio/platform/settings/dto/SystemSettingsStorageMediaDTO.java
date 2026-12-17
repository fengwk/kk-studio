package fun.fengwk.kkstudio.platform.settings.dto;

import lombok.Data;

/** storageMedia section：上传/S3 预签名、Canvas 媒体处理与请求时图片档位/数量。 */
@Data
public class SystemSettingsStorageMediaDTO {

  private Long uploadExpiresSeconds;

  private Long s3PresignDefaultExpiresSeconds;

  private Long s3PresignMaxExpiresSeconds;

  private Long canvasMediaProcessTimeoutMillis;

  private Integer thumbnailMaxDimension;

  private Integer thumbnailQuality;

  /** 请求时图片输入档位的规范 wire 名称（720P / 1080P / ORIGINAL）。 */
  private String imageTier;

  private Integer maxImagesPerRequest;
}
