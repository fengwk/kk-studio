package fun.fengwk.kkstudio.platform.storage.configuration;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Storage Maintenance 的部署级轮询、上传清理 lease 与对象墓碑退休余量配置。 */
@ConfigurationProperties(prefix = "kk-studio.storage.maintenance")
@Data
public class StorageMaintenanceProperties {

  /** 后台兜底轮询间隔。 */
  private Duration pollDelay = Duration.ofSeconds(30);

  /** 过期上传对象清理的所有权 lease。 */
  private Duration cleanupLease = Duration.ofMinutes(5);

  /** 对象清理墓碑未到退休时刻前的最长复扫间隔，同时作为退休确认清扫认领后的租约推进间隔。 */
  private Duration objectCleanupInterval = Duration.ofHours(24);

  /** 对象清理墓碑删除失败后的短重试间隔，避免头部阻塞并让其它到期记录继续推进。 */
  private Duration objectCleanupRetryDelay = Duration.ofSeconds(30);

  /** 外部预签名 PUT 过期后附加的时钟偏移（SigV4 允许偏差）与在途请求体落盘余量。 */
  private Duration objectCleanupPresignedGrace = Duration.ofMinutes(30);

  /** 服务端硬超时写入边界之后附加的时钟与对象存储服务端落盘余量。 */
  private Duration objectCleanupServerWriteGrace = Duration.ofMinutes(5);
}
