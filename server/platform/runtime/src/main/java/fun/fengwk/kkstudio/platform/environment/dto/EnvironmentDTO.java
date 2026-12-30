package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Environment 卡片资源：稳定配置属性与当前 live 连接投影。 */
@Data
public class EnvironmentDTO {
  private String id;
  private String name;

  /** 卡片备注；保存后立即影响展示，不依赖 Daemon READY。 */
  private @Nullable String note;

  /** Whether P2P is restricted to the environment owner. */
  private boolean relayOnly;

  /** Daemon configuration without MCP secrets. */
  private EnvironmentDefinitionDTO daemonConfig;

  private List<String> mcpServerIds = List.of();
  private List<String> skillPackageIds = List.of();

  /** 当前连接状态；租约已过期的连接派生为 OFFLINE。 */
  private EnvironmentStatus status;

  private Map<String, Boolean> variables;

  /**
   * 当前状态仍然成立的截止时间：有效连接取 {@code leaseUntil}；无连接或已失效时为 null。
   *
   * <p>它是同一连接行事实的只读时间投影（不是被持久化的过期状态）：服务端读取时用同一时钟派生，浏览器只按它安排一次回读。
   *
   * <p>这是本 DTO 唯一显式输出 null 的可空字段：null 本身就是「当前没有截止时间」的权威值，缺省视为契约违规；其余可空字段按全局 NON_NULL 策略在值为 null
   * 时省略。
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Instant statusExpiresAt;

  /** 最近活跃时间。 */
  private @Nullable Instant lastSeenAt;

  /** 最近一次被接受的 READY 宿主操作系统；从未 READY 时为 null。 */
  private @Nullable DaemonOperatingSystem operatingSystem;

  /** 最近一次被接受的 READY 宿主 IANA 时区 ID；从未 READY 时为 null。 */
  private @Nullable String timeZone;

  /** 最近一次被接受的 READY 宿主 Daemon 进程用户；从未 READY 时为 null。仅用于展示，不是 cwd 或默认 workdir。 */
  private @Nullable String userName;

  /** 最近一次被接受的 READY 宿主进程用户 canonical HOME；从未 READY 时为 null。仅用于展示，不是默认 workdir。 */
  private @Nullable String homeDirectory;

  /**
   * 最近一次被接受的 READY 上报的实际 Daemon 构建版本（JAR manifest {@code Implementation-Version}，未打包时为 {@code
   * development}）；从未 READY 时为 null。它与下方 CAS {@code version} 是两个不同事实：前者是运行中的二进制版本，后者是配置行的乐观锁版本。
   */
  private @Nullable String daemonVersion;

  /** 当前配置最近一次应用失败的能力配置问题；只随 owner-scoped Environment 卡片返回。 */
  private List<EnvironmentConfigurationProblemDTO> configurationProblems;

  /** 当前 READY 连接支持的原子能力及协商启用状态。 */
  private List<EnvironmentCapabilityDTO> capabilities;

  /** CAS 版本；wire 上为 canonical 非负十进制字符串。 */
  private Long version;

  private Instant createdAt;
  private Instant updatedAt;
}
