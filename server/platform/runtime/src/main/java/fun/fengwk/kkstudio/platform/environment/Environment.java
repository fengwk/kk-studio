package fun.fengwk.kkstudio.platform.environment;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

/** Owner-scoped Environment with versioned configuration. */
@Data
public class Environment {
  private UUID id;
  private UUID ownerUserId;
  private @Nullable Instant deletedAt;
  private String name;
  private @Nullable String note;
  private boolean relayOnly;
  @lombok.ToString.Exclude private @Nullable String registrationTokenHash;

  /** 持久化的完整 Daemon 配置 canonical JSON（含秘密，绝不写入管理面 DTO）。 */
  @lombok.ToString.Exclude private String configJson;

  private Long version;
  private Instant createdAt;
  private Instant updatedAt;
}
