package fun.fengwk.kkstudio.ide.view;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;

import java.util.Objects;
import java.util.UUID;

/** 一次 IDE 浏览器会话绑定的全部事实，票据兑换前后不变。 */
public record IdeBrowserSessionBinding(
    DaemonConnectionIdentity identity,
    String viewId,
    long bindingEpoch,
    String workspacePath,
    UUID userId,
    @Nullable UUID chatSpaceId,
    StudioSessionDigest studioSessionDigest,
    String studioOrigin,
    String ideOrigin) {

  public IdeBrowserSessionBinding {
    identity = Objects.requireNonNull(identity, "identity");
    viewId = Objects.requireNonNull(viewId, "viewId");
    if (bindingEpoch <= 0) {
      throw new IllegalArgumentException("bindingEpoch must be positive");
    }
    workspacePath = Objects.requireNonNull(workspacePath, "workspacePath");
    userId = Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(studioSessionDigest, "studioSessionDigest");
    studioOrigin = Objects.requireNonNull(studioOrigin, "studioOrigin");
    ideOrigin = Objects.requireNonNull(ideOrigin, "ideOrigin");
  }

  @Override
  public String toString() {
    return "IdeBrowserSessionBinding[identity="
        + identity
        + ", viewId="
        + viewId
        + ", bindingEpoch="
        + bindingEpoch
        + ", workspacePath="
        + workspacePath
        + ", userId="
        + userId
        + ", chatSpaceId="
        + chatSpaceId
        + ", studioSessionDigest=<redacted>, studioOrigin="
        + studioOrigin
        + ", ideOrigin="
        + ideOrigin
        + "]";
  }

  public EnvironmentId environmentId() {
    return identity.environmentId();
  }
}
