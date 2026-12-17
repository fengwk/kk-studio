package fun.fengwk.kkstudio.ide.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;

import java.util.UUID;

/** 开窗请求携带已登记意图与可选的显式 ChatSpace 使用范围；viewId 只出现在路径中。 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "action")
@JsonSubTypes({
  @JsonSubTypes.Type(value = EnvironmentIdeOpenViewDTO.Create.class, name = "create"),
  @JsonSubTypes.Type(value = EnvironmentIdeOpenViewDTO.Resume.class, name = "resume"),
  @JsonSubTypes.Type(value = EnvironmentIdeOpenViewDTO.Recover.class, name = "recover")
})
public sealed interface EnvironmentIdeOpenViewDTO {

  String browserSessionId();

  String eventNodeId();

  String connectionId();

  String claimId();

  String intentRevision();

  @Nullable String chatSpaceId();

  default @Nullable UUID parsedChatSpaceId() {
    String value = chatSpaceId();
    return value == null ? null : Uuids.parseCanonical(value, "chatSpaceId");
  }

  IdeOpenIntent toIntent();

  /** 恢复围栏可以缺省，但显式 null 不是有效的围栏值。 */
  final class RecoveryFieldDeserializer extends ValueDeserializer<String> {
    @Override
    public String deserialize(JsonParser parser, DeserializationContext context) {
      if (parser.currentToken() != JsonToken.VALUE_STRING) {
        throw DatabindException.from(parser, "expected a textual IDE recovery fence");
      }
      return parser.getString();
    }

    @Override
    public String getNullValue(DeserializationContext context) {
      throw DatabindException.from(context.getParser(), "IDE recovery fence cannot be null");
    }

    @Override
    public @Nullable String getAbsentValue(DeserializationContext context) {
      return null;
    }
  }

  record Create(
      @JsonProperty(required = true) String browserSessionId,
      @JsonProperty(required = true) String eventNodeId,
      @JsonProperty(required = true) String connectionId,
      @JsonProperty(required = true) String claimId,
      @JsonProperty(required = true) String intentRevision,
      @Nullable String directory,
      @Nullable String chatSpaceId)
      implements EnvironmentIdeOpenViewDTO {
    public Create(
        String browserSessionId,
        String eventNodeId,
        String connectionId,
        String claimId,
        String intentRevision,
        @Nullable String directory) {
      this(browserSessionId, eventNodeId, connectionId, claimId, intentRevision, directory, null);
    }

    @Override
    public IdeOpenIntent toIntent() {
      return new IdeOpenIntent.Create(directory);
    }
  }

  record Resume(
      @JsonProperty(required = true) String browserSessionId,
      @JsonProperty(required = true) String eventNodeId,
      @JsonProperty(required = true) String connectionId,
      @JsonProperty(required = true) String claimId,
      @JsonProperty(required = true) String intentRevision,
      @JsonProperty(required = true) String expectedDaemonInstanceId,
      @JsonProperty(required = true) String expectedBindingEpoch,
      @Nullable String chatSpaceId)
      implements EnvironmentIdeOpenViewDTO {
    public Resume(
        String browserSessionId,
        String eventNodeId,
        String connectionId,
        String claimId,
        String intentRevision,
        String expectedDaemonInstanceId,
        String expectedBindingEpoch) {
      this(
          browserSessionId,
          eventNodeId,
          connectionId,
          claimId,
          intentRevision,
          expectedDaemonInstanceId,
          expectedBindingEpoch,
          null);
    }

    @Override
    public IdeOpenIntent toIntent() {
      return new IdeOpenIntent.Resume(
          Uuids.parseCanonical(expectedDaemonInstanceId, "expectedDaemonInstanceId"),
          DecimalLongs.parsePositive(expectedBindingEpoch, "expectedBindingEpoch"));
    }
  }

  record Recover(
      @JsonProperty(required = true) String browserSessionId,
      @JsonProperty(required = true) String eventNodeId,
      @JsonProperty(required = true) String connectionId,
      @JsonProperty(required = true) String claimId,
      @JsonProperty(required = true) String intentRevision,
      @JsonProperty(required = true) String originalClaimId,
      @JsonProperty(required = true) String originalEventNodeId,
      @JsonProperty(required = true) String originalConnectionId,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @JsonDeserialize(using = RecoveryFieldDeserializer.class)
          @Nullable String expectedDaemonInstanceId,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @JsonDeserialize(using = RecoveryFieldDeserializer.class)
          @Nullable String expectedBindingEpoch,
      @Nullable String chatSpaceId)
      implements EnvironmentIdeOpenViewDTO {
    public Recover(
        String browserSessionId,
        String eventNodeId,
        String connectionId,
        String claimId,
        String intentRevision,
        String originalClaimId,
        String originalEventNodeId,
        String originalConnectionId,
        @Nullable String expectedDaemonInstanceId,
        @Nullable String expectedBindingEpoch) {
      this(
          browserSessionId,
          eventNodeId,
          connectionId,
          claimId,
          intentRevision,
          originalClaimId,
          originalEventNodeId,
          originalConnectionId,
          expectedDaemonInstanceId,
          expectedBindingEpoch,
          null);
    }

    public Recover {
      if (expectedBindingEpoch != null && expectedDaemonInstanceId == null) {
        throw new IllegalArgumentException("expected instance is required with an epoch");
      }
    }

    @Override
    public IdeOpenIntent toIntent() {
      return new IdeOpenIntent.Recover(
          Uuids.parseCanonical(originalClaimId, "originalClaimId"),
          new ConnectionIdentity(
              Uuids.parseCanonical(originalEventNodeId, "originalEventNodeId"),
              Uuids.parseCanonical(originalConnectionId, "originalConnectionId")),
          expectedDaemonInstanceId == null
              ? null
              : Uuids.parseCanonical(expectedDaemonInstanceId, "expectedDaemonInstanceId"),
          expectedBindingEpoch == null
              ? null
              : DecimalLongs.parsePositive(expectedBindingEpoch, "expectedBindingEpoch"));
    }
  }
}
