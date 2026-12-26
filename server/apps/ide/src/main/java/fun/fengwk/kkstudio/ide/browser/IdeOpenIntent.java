package fun.fengwk.kkstudio.ide.browser;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.resource.ResourceRef;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 冻结的开窗输入；同一形状同时用于 WS 登记与节点间许可核验。 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "action")
@JsonSubTypes({
  @JsonSubTypes.Type(value = IdeOpenIntent.Create.class, name = "create"),
  @JsonSubTypes.Type(value = IdeOpenIntent.Resume.class, name = "resume"),
  @JsonSubTypes.Type(value = IdeOpenIntent.Recover.class, name = "recover")
})
public sealed interface IdeOpenIntent
    permits IdeOpenIntent.Create, IdeOpenIntent.Resume, IdeOpenIntent.Recover {

  record Create(String directory) implements IdeOpenIntent {
    public Create {
      requireDirectory(directory);
    }
  }

  record Resume(UUID expectedDaemonInstanceId, long expectedBindingEpoch) implements IdeOpenIntent {
    public Resume {
      Objects.requireNonNull(expectedDaemonInstanceId, "expectedDaemonInstanceId");
      requirePositive(expectedBindingEpoch);
    }
  }

  record Recover(
      UUID originalClaimId,
      ConnectionIdentity originalConnection,
      UUID expectedDaemonInstanceId,
      Long expectedBindingEpoch)
      implements IdeOpenIntent {
    public Recover {
      Objects.requireNonNull(originalClaimId, "originalClaimId");
      Objects.requireNonNull(originalConnection, "originalConnection");
      if (expectedBindingEpoch != null && expectedDaemonInstanceId == null) {
        throw new IllegalArgumentException("expected instance is required with an epoch");
      }
      if (expectedBindingEpoch != null) {
        requirePositive(expectedBindingEpoch);
      }
    }
  }

  default UUID expectedDaemonInstanceId() {
    return null;
  }

  /** 解码包含公共身份字段的平铺对象，拒绝其它 action 的字段或错误 JSON 类型。 */
  static IdeOpenIntent decode(ObjectNode node, Set<String> commonFields) {
    Set<String> required = new HashSet<>(commonFields);
    required.add("action");
    return switch (JsonCodecSupport.text(node, "action")) {
      case "create" -> {
        JsonCodecSupport.requireFields(node, required, Set.of("directory"), "create intent");
        yield new Create(JsonCodecSupport.decodeNullableText(node, "directory"));
      }
      case "resume" -> {
        required.addAll(Set.of("expectedDaemonInstanceId", "expectedBindingEpoch"));
        JsonCodecSupport.requireFields(node, required, "resume intent");
        yield new Resume(
            uuid(node, "expectedDaemonInstanceId"), positive(node, "expectedBindingEpoch"));
      }
      case "recover" -> {
        required.addAll(Set.of("originalClaimId", "originalEventNodeId", "originalConnectionId"));
        JsonCodecSupport.requireFields(
            node,
            required,
            Set.of("expectedDaemonInstanceId", "expectedBindingEpoch"),
            "recover intent");
        yield new Recover(
            uuid(node, "originalClaimId"),
            new ConnectionIdentity(
                uuid(node, "originalEventNodeId"), uuid(node, "originalConnectionId")),
            node.has("expectedDaemonInstanceId") ? uuid(node, "expectedDaemonInstanceId") : null,
            node.has("expectedBindingEpoch") ? positive(node, "expectedBindingEpoch") : null);
      }
      default -> throw new IllegalArgumentException("unknown open intent action");
    };
  }

  private static UUID uuid(ObjectNode node, String field) {
    return Uuids.parseCanonical(JsonCodecSupport.text(node, field), field);
  }

  private static long positive(ObjectNode node, String field) {
    return DecimalLongs.parsePositive(JsonCodecSupport.text(node, field), field);
  }

  private static void requirePositive(long epoch) {
    if (epoch <= 0) {
      throw new IllegalArgumentException("expectedBindingEpoch must be positive");
    }
  }

  /** 目录：null 表示未指定；非 null 必须非空白、合法 Unicode、不超过 4096 个码点且不含控制字符（C0、DEL 与 C1）。 */
  static String requireDirectory(String value) {
    if (value == null) {
      return null;
    }
    if (value.isBlank()) {
      throw DomainException.validation("environment", "directory must not be blank when present");
    }
    try {
      ResourceRef.utf8Length(value, "directory");
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("environment", "directory must be valid Unicode", error);
    }
    if (value.codePointCount(0, value.length()) > 4096) {
      throw DomainException.validation("environment", "directory exceeds 4096 characters");
    }
    if (value.codePoints().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          "environment", "directory must not contain control characters");
    }
    return value;
  }
}
