package fun.fengwk.kkstudio.ide.browser;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Base64;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Owner 向事件节点申请的一次性开窗许可。许可不代表 Daemon 已执行命令。 */
public final class IdeOpenAdmission {

  private static final Set<String> REQUEST_FIELDS =
      Set.of(
          "eventNodeId",
          "connectionId",
          "userId",
          "browserSessionId",
          "environmentId",
          "viewId",
          "claimId",
          "intentRevision",
          "candidateDaemonInstanceId");

  private IdeOpenAdmission() {}

  public record Request(
      ConnectionIdentity identity,
      UUID userId,
      UUID browserSessionId,
      EnvironmentId environmentId,
      UUID viewId,
      UUID claimId,
      long intentRevision,
      IdeOpenIntent intent,
      UUID candidateDaemonInstanceId) {
    public Request {
      Objects.requireNonNull(identity, "identity");
      Objects.requireNonNull(userId, "userId");
      Objects.requireNonNull(browserSessionId, "browserSessionId");
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(viewId, "viewId");
      Objects.requireNonNull(claimId, "claimId");
      Objects.requireNonNull(intent, "intent");
      Objects.requireNonNull(candidateDaemonInstanceId, "candidateDaemonInstanceId");
      if (intentRevision <= 0) {
        throw new IllegalArgumentException("intentRevision must be positive");
      }
    }

    public static Request fromJson(JsonNode value) {
      ObjectNode node = JsonCodecSupport.object(value, "open admission request");
      IdeOpenIntent intent = IdeOpenIntent.decode(node, REQUEST_FIELDS);
      return new Request(
          new ConnectionIdentity(uuid(node, "eventNodeId"), uuid(node, "connectionId")),
          uuid(node, "userId"),
          uuid(node, "browserSessionId"),
          EnvironmentId.parse(JsonCodecSupport.text(node, "environmentId")),
          uuid(node, "viewId"),
          uuid(node, "claimId"),
          DecimalLongs.parsePositive(
              JsonCodecSupport.text(node, "intentRevision"), "intentRevision"),
          intent,
          uuid(node, "candidateDaemonInstanceId"));
    }

    public ObjectNode toJson() {
      ObjectNode node = JsonNodeFactory.instance.objectNode();
      node.put("eventNodeId", identity.eventNodeId().toString());
      node.put("connectionId", identity.connectionId().toString());
      node.put("userId", userId.toString());
      node.put("browserSessionId", browserSessionId.toString());
      node.put("environmentId", environmentId.toString());
      node.put("viewId", viewId.toString());
      node.put("claimId", claimId.toString());
      node.put("intentRevision", Long.toString(intentRevision));
      node.put("candidateDaemonInstanceId", candidateDaemonInstanceId.toString());
      intent.encodeFields(node);
      return node;
    }
  }

  public enum Decision {
    /** 首次固定 Daemon 实例；仅 create/resume 可据此向相同实例发命令。 */
    FIRST,
    /** 已裁决；只允许读取原结果。 */
    REPLAY
  }

  public record Result(Decision decision, UUID daemonInstanceId, String publicKey) {
    public Result {
      Objects.requireNonNull(decision, "decision");
      Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
      Objects.requireNonNull(publicKey, "publicKey");
    }

    public Result(Decision decision, UUID daemonInstanceId) {
      this(
          decision,
          daemonInstanceId,
          Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
    }

    public static Result fromJson(JsonNode value) {
      ObjectNode node = JsonCodecSupport.object(value, "open admission result");
      JsonCodecSupport.requireFields(
          node, Set.of("decision", "daemonInstanceId", "publicKey"), "open admission result");
      return new Result(
          Decision.valueOf(JsonCodecSupport.text(node, "decision")),
          uuid(node, "daemonInstanceId"),
          JsonCodecSupport.text(node, "publicKey"));
    }
  }

  public static DomainException staleBinding() {
    return DomainException.conflict(
        "STALE_BINDING", "browser open intent or daemon instance no longer matches");
  }

  private static UUID uuid(ObjectNode node, String field) {
    return Uuids.parseCanonical(JsonCodecSupport.text(node, field), field);
  }
}
