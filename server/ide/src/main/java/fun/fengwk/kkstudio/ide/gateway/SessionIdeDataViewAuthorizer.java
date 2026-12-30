package fun.fengwk.kkstudio.ide.gateway;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeGenerationState;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 将 view 作用域 cookie 映射为数据入口授权；绑定事实只读取唯一权威快照。 */
@Component
public final class SessionIdeDataViewAuthorizer implements IdeDataViewAuthorizer {

  private final IdeBrowserSessionRegistry sessions;
  private final IdeViewSnapshotStore snapshots;
  private final IdeCommandTransport transport;
  private final SpaceAccess spaceAccess;

  public SessionIdeDataViewAuthorizer(
      IdeBrowserSessionRegistry sessions,
      IdeViewSnapshotStore snapshots,
      IdeCommandTransport transport,
      SpaceAccess spaceAccess) {
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.spaceAccess = Objects.requireNonNull(spaceAccess, "spaceAccess");
  }

  @Override
  public Optional<IdeDataViewAccess> authorize(
      EnvironmentId environmentId, UUID viewId, String cookieHeader) {
    if (cookieHeader == null) {
      return Optional.empty();
    }
    String name = IdeGatewayConstants.SESSION_COOKIE_NAME;
    String token = null;
    for (String part : cookieHeader.split(";")) {
      int equals = part.indexOf('=');
      if (equals >= 0 && name.equals(part.substring(0, equals).trim())) {
        if (token != null) {
          return Optional.empty();
        }
        token = part.substring(equals + 1).trim();
      }
    }
    if (!IdeDataHeaderPolicy.isValidSessionCookieValue(token)) {
      return Optional.empty();
    }
    Optional<IdeBrowserSessionBinding> session =
        sessions.lookup(token, environmentId, viewId.toString());
    if (session.isEmpty()) {
      return Optional.empty();
    }
    IdeBrowserSessionBinding value = session.get();
    if (!spaceAccess.canUseEnvironment(value.userId(), environmentId.value())) {
      return Optional.empty();
    }
    if (IdeGenerationState.of(transport, value.identity()) == IdeGenerationState.REPLACED) {
      return Optional.empty();
    }
    return snapshots
        .snapshot(value.identity())
        .flatMap(snapshot -> snapshot.find(viewId))
        .filter(view -> view.state() == IdeViewState.OPEN)
        .filter(view -> !view.bindingReleased())
        .filter(view -> view.bindingEpoch() == value.bindingEpoch())
        .filter(view -> view.workspacePath().equals(value.workspacePath()))
        .map(
            view ->
                new IdeDataViewAccess(
                    value.identity(), viewId, value.bindingEpoch(), Set.of(view.workspacePath())));
  }
}
