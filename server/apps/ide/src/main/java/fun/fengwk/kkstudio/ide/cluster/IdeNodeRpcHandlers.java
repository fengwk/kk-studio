package fun.fengwk.kkstudio.ide.cluster;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentQuery;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentReply;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRpc;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRpc.ProofQuery;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRpc.ProofReply;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.AttachmentCommand;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.BindingCommand;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.ChangeDirectory;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.CloseView;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.Empty;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.ListWindows;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.OpenView;
import fun.fengwk.kkstudio.ide.cluster.IdeNodeRpc.WindowList;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.util.UUID;

/** Registers local IDE operations; every handler executes on the addressed node only. */
@Component
public class IdeNodeRpcHandlers {

  private final ClusterNodeRegistry nodeRegistry;
  private final UUID localNodeId;
  private final IdeViewService ideViewService;
  private final IdeBrowserUseRegistry browserUseRegistry;

  public IdeNodeRpcHandlers(
      NodeRpc rpc,
      ClusterNodeRegistry nodeRegistry,
      @Qualifier("nodeInstanceId") UUID localNodeId,
      IdeViewService ideViewService,
      IdeBrowserUseRegistry browserUseRegistry) {
    this.nodeRegistry = nodeRegistry;
    this.localNodeId = localNodeId;
    this.ideViewService = ideViewService;
    this.browserUseRegistry = browserUseRegistry;
    rpc.register(IdeNodeRpc.OPEN_VIEW, this::openView);
    rpc.register(IdeNodeRpc.CHANGE_DIRECTORY, this::changeDirectory);
    rpc.register(IdeNodeRpc.LIST_WINDOWS, this::listWindows);
    rpc.register(IdeNodeRpc.FOCUS_TERMINAL, this::focusTerminal);
    rpc.register(IdeNodeRpc.OPEN_ATTACHMENT, this::openAttachment);
    rpc.register(IdeNodeRpc.COLLAPSE_MOBILE, this::collapseMobile);
    rpc.register(IdeNodeRpc.CLOSE_VIEW, this::closeView);
    rpc.register(IdeBrowserUseRpc.CLAIM_OPEN_INTENT, this::claimOpenIntent);
    rpc.register(IdeBrowserUseRpc.FIND_EXACT_INTENT, this::findExactIntent);
    rpc.register(IdeBrowserUseRpc.ACTIVE_BOUND_PROOFS, this::activeBoundProofs);
  }

  private EnvironmentIdeViewDTO openView(UUID peer, OpenView request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          IdeOpenViewCommand command = request.command();
          return ideViewService.openView(
              environment,
              request.viewId(),
              command.request(),
              request.principal(),
              command.studioSessionDigest(),
              command.studioOrigin(),
              command.ideOrigin());
        });
  }

  private EnvironmentIdeViewDTO changeDirectory(UUID peer, ChangeDirectory request)
      throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          return ideViewService.changeDirectory(
              environment, request.viewId(), request.command(), request.principal());
        });
  }

  private WindowList listWindows(UUID peer, ListWindows request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          return new WindowList(
              ideViewService.listManagedWindows(environment, request.principalUserId()));
        });
  }

  private Empty focusTerminal(UUID peer, BindingCommand request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          ideViewService.focusTerminal(
              environment, request.viewId(), request.command(), request.principal());
          return new Empty();
        });
  }

  private Empty openAttachment(UUID peer, AttachmentCommand request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          ideViewService.openAttachment(
              environment,
              request.viewId(),
              request.sessionId(),
              request.resourceId(),
              request.principal(),
              request.command());
          return new Empty();
        });
  }

  private Empty collapseMobile(UUID peer, BindingCommand request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          ideViewService.collapseMobile(
              environment, request.viewId(), request.command(), request.principal());
          return new Empty();
        });
  }

  private Empty closeView(UUID peer, CloseView request) throws IOException {
    return execute(
        () -> {
          EnvironmentId environment = requireLocalOwner(request.environmentId());
          ideViewService.closeView(
              environment, request.viewId(), request.command(), request.principal());
          return new Empty();
        });
  }

  private IdeOpenAdmission.Result claimOpenIntent(UUID peer, IdeOpenAdmission.Request request)
      throws IOException {
    return execute(
        () -> {
          requireLocalEventNode(request.identity());
          return browserUseRegistry.claimOpenIntent(request);
        });
  }

  private IdeBrowserUseIntentReply findExactIntent(UUID peer, IdeBrowserUseIntentQuery request)
      throws IOException {
    return execute(
        () -> {
          requireLocalEventNode(request.identity());
          boolean matched =
              browserUseRegistry
                      .findExactIntent(
                          request.identity(),
                          request.browserSession(),
                          request.environment(),
                          request.view(),
                          request.claim())
                      .isPresent()
                  && browserUseRegistry
                      .userId(request.identity())
                      .filter(request.user()::equals)
                      .isPresent();
          return new IdeBrowserUseIntentReply(matched);
        });
  }

  private ProofReply activeBoundProofs(UUID peer, ProofQuery request) throws IOException {
    return execute(
        () -> {
          requireLocalEventNode(request.identity());
          UUID user = browserUseRegistry.userId(request.identity()).orElse(null);
          IdeBrowserUse usage =
              browserUseRegistry
                  .activeBoundProofs(request.identity(), request.browserSessionId())
                  .orElse(null);
          return new ProofReply(
              user != null && usage != null,
              request.identity(),
              request.browserSessionId(),
              user,
              usage);
        });
  }

  private void requireLocalEventNode(ConnectionIdentity identity) {
    if (!localNodeId.equals(identity.eventNodeId())) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser-use RPC does not match this node's event identity");
    }
  }

  private EnvironmentId requireLocalOwner(UUID environmentId) {
    EnvironmentId environment = EnvironmentId.of(environmentId);
    if (nodeRegistry.route(environment).filter(ClusterOwnerRoute::local).isEmpty()) {
      throw DomainException.unavailable(
          "DAEMON_NOT_READY", "internal IDE request does not match this node's READY owner route");
    }
    return environment;
  }

  private static <T> T execute(ThrowingSupplier<T> action) throws IOException {
    try {
      return action.get();
    } catch (DomainException error) {
      String reason = error.reason() == null ? "" : error.reason();
      String resource = error.resource() == null ? "" : error.resource();
      throw new NodeRpc.Failure(
          "domain:" + error.code().name() + ":" + reason + ":" + resource, error.getMessage());
    }
  }

  @FunctionalInterface
  private interface ThrowingSupplier<T> {
    T get();
  }
}
