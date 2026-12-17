package fun.fengwk.kkstudio.platform.storage.media;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;

/**
 * 存储媒体处理与上传暂存的部署级二进制/临时目录与硬截止配置。
 *
 * <p>单次子进程超时、缩略图维度/质量与上传有效期等非敏感运行参数由 SystemSettings.storageMedia 提供；{@code operationTimeout}
 * 约束单次探针或预览生成（含 S3 传输、子进程执行与预览回写）的整体硬截止。
 */
@ConfigurationProperties(prefix = "kk-studio.storage.media")
@Data
public class StorageMediaProperties {

  /** ffprobe 可执行文件（可含绝对路径），默认取 PATH 中的 {@code ffprobe}。 */
  private String ffprobeBinary = "ffprobe";

  /** ffmpeg 可执行文件（可含绝对路径），默认取 PATH 中的 {@code ffmpeg}。 */
  private String ffmpegBinary = "ffmpeg";

  /** 媒体处理与服务端上传暂存（spool）的临时目录；不存在时按需创建。 */
  private Path tempDir = Path.of(System.getProperty("java.io.tmpdir"));

  /** 单次媒体探针或预览生成（含 S3 传输、子进程执行与结果回写）的部署级整体硬截止。 */
  private Duration operationTimeout = Duration.ofMinutes(5);
}
