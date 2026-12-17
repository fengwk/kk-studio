package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;

import java.time.Instant;

/** A recent execution root previously accepted or started by the authenticated Actor. */
@Data
public class HarnessActorThreadDTO {
  private String threadId;
  private String sessionId;
  private String name;
  private String headEntryId;
  private String status;
  private String currentActorId;
  private String chatSpaceId;
  private String chatSpaceName;
  private long version;
  private Instant updatedAt;
}
