package fun.fengwk.kkstudio.platform.environment;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;

import java.time.Instant;
import java.util.UUID;

/** Owner-scoped Environment with versioned configuration. */
@Data
public class Environment {
  private UUID id;
  private UUID ownerUserId;
  private @Nullable Instant archivedAt;
  private String name;
  private @Nullable String note;
  private boolean relayOnly;
  @lombok.ToString.Exclude private @Nullable String registrationTokenHash;
  private DaemonConfigDTO daemonConfig;
  private Long version;
  private Instant createdAt;
  private Instant updatedAt;
}
