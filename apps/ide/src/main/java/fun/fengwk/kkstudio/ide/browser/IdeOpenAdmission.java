package fun.fengwk.kkstudio.ide.browser;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Objects;
import java.util.UUID;

/** Owner 向事件节点申请的一次性开窗许可。许可不代表 Daemon 已执行命令。 */
public final class IdeOpenAdmission {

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
  }

  public static DomainException staleBinding() {
    return DomainException.conflict(
        "STALE_BINDING", "browser open intent or daemon instance no longer matches");
  }
}
