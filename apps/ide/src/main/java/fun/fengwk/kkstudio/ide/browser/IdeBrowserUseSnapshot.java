package fun.fengwk.kkstudio.ide.browser;

import fun.fengwk.kkstudio.common.id.Uuids;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 事件节点返回的已绑定使用证明快照；只包含带 binding epoch、当前仍可续租的持有项。 */
public record IdeBrowserUseSnapshot(
    String eventNodeId,
    String connectionId,
    String browserSessionId,
    String userId,
    Long revision,
    String publicKey,
    String loginSessionId,
    List<View> views) {

  public IdeBrowserUseSnapshot {
    eventNodeId = Objects.requireNonNull(eventNodeId, "eventNodeId");
    connectionId = Objects.requireNonNull(connectionId, "connectionId");
    browserSessionId = Objects.requireNonNull(browserSessionId, "browserSessionId");
    userId = Uuids.parseCanonical(Objects.requireNonNull(userId, "userId"), "userId").toString();
    revision = Objects.requireNonNull(revision, "revision");
    publicKey = Objects.requireNonNull(publicKey, "publicKey");
    views = List.copyOf(Objects.requireNonNull(views, "views"));
  }

  /** 单个已绑定持有项；bindingEpoch 是正整数。 */
  public record View(String environmentId, String viewId, String claimId, Long bindingEpoch) {

    public View {
      environmentId = Objects.requireNonNull(environmentId, "environmentId");
      viewId = Objects.requireNonNull(viewId, "viewId");
      claimId = Objects.requireNonNull(claimId, "claimId");
      bindingEpoch = Objects.requireNonNull(bindingEpoch, "bindingEpoch");
    }
  }

  public static IdeBrowserUseSnapshot from(
      ConnectionIdentity identity, UUID userId, IdeBrowserUse activeBoundProofs) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(activeBoundProofs, "activeBoundProofs");
    List<View> viewBodies =
        activeBoundProofs.views().stream()
            .map(
                view ->
                    new View(
                        view.environmentId().toString(),
                        view.viewId().toString(),
                        view.claimId().toString(),
                        view.bindingEpoch()))
            .toList();
    return new IdeBrowserUseSnapshot(
        identity.eventNodeId().toString(),
        identity.connectionId().toString(),
        activeBoundProofs.browserSessionId().toString(),
        userId.toString(),
        activeBoundProofs.revision(),
        activeBoundProofs.publicKey(),
        activeBoundProofs.loginSessionId() == null
            ? null
            : activeBoundProofs.loginSessionId().toString(),
        viewBodies);
  }

  /** 严格还原 typed usage；wire 身份非法或列表为空时抛 {@link IllegalArgumentException}。 */
  public IdeBrowserUse toUsage() {
    if (views.isEmpty()) {
      throw new IllegalArgumentException("active browser usage snapshot must not be empty");
    }
    List<IdeBrowserUseView> parsed =
        views.stream()
            .map(
                view ->
                    IdeBrowserUseView.parse(
                        view.environmentId(), view.viewId(), view.claimId(), view.bindingEpoch()))
            .toList();
    return IdeBrowserUse.parse(browserSessionId, revision, parsed, publicKey)
        .withLoginSessionId(
            loginSessionId == null ? null : Uuids.parseCanonical(loginSessionId, "loginSessionId"));
  }
}
