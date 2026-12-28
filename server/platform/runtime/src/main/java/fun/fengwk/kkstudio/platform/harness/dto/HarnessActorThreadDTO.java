package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;

import java.time.Instant;

/** A recent execution root previously accepted or started by the authenticated Actor. */
@Data
@JsonPropertyOrder({
  "threadId",
  "name",
  "status",
  "currentActorId",
  "chatSpaceId",
  "chatSpaceName",
  "updatedAt"
})
public class HarnessActorThreadDTO {
  private String threadId;
  private String name;

  /** Thread 活动四态：RUNNING / EXIT_PENDING / WAITING / IDLE。 */
  private ThreadRuntimeStatus status;

  private @Nullable String currentActorId;

  @JsonProperty("chatSpaceId")
  private String spaceId;

  @JsonProperty("chatSpaceName")
  private String spaceName;

  private Instant updatedAt;

  /**
   * Latest closed Turn result owned by this actor; null when this actor has no closed Turn here.
   */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable HarnessLastExecutionDTO lastExecution;
}
