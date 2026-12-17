package fun.fengwk.kkstudio.platform.storage.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * 全局 Blob 存储上传预约请求体。
 *
 * <p>{@code filename}、{@code mediaType}、{@code sizeBytes}、{@code sha256} 全部必填： 服务端以此生成预签名 PUT 的
 * {@code x-amz-checksum-sha256} 与 {@code Content-Type}，并在 complete 时校验对象真实大小与校验和。
 *
 * @author fengwk
 */
@Data
public class StorageUploadReserveRequestDTO {

  /** 必填原始文件名：非空白且不超过 512 字符。 */
  private String filename;

  /** 必填：实际上传字节的合法 MIME（≤255 字符、不含控制字符），作为预签名 PUT 的 signed header。 */
  private String mediaType;

  /** 必填声明的字节大小：非负。 */
  private Long sizeBytes;

  /** 必填声明的 SHA-256：64 位十六进制摘要（大小写均可，服务端统一小写）。 */
  private String sha256;

  /** 可选免传证明：当前用户持有的有效 READY 上传 ID；不能复用时仍需 PUT。 */
  private @Nullable UUID reuseUploadId;

  /** 图像缩放前的原始像素宽度；非图片为空。 */
  private @Nullable Integer originalWidth;

  /** 图像缩放前的原始像素高度；非图片为空。 */
  private @Nullable Integer originalHeight;

  /** 实际上传字节的像素宽度；非图片为空。 */
  private @Nullable Integer storedWidth;

  /** 实际上传字节的像素高度；非图片为空。 */
  private @Nullable Integer storedHeight;
}
