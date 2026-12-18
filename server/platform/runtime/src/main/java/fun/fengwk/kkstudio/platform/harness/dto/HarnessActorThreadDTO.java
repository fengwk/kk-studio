package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Data;

import java.time.Instant;

/** A recent execution root previously accepted or started by the authenticated Actor. */
@Data
@JsonPropertyOrder({
  "threadId",
  "sessionId",
  "name",
  "headEntryId",
  "status",
  "currentActorId",
  "chatSpaceId",
  "chatSpaceName",
  "version",
  "updatedAt"
})
public class HarnessActorThreadDTO {
  private String threadId;
  private String sessionId;
  private String name;
  private String headEntryId;
  private String status;
  private String currentActorId;

  @JsonProperty("chatSpaceId")
  private String spaceId;

  @JsonProperty("chatSpaceName")
  private String spaceName;

  private long version;
  private Instant updatedAt;
}
