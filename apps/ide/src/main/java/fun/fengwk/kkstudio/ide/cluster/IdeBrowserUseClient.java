package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentQuery;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Routes browser-use admission and proof RPCs directly to their event node without retries. */
public final class IdeBrowserUseClient {

  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(5);

  private final NodeRpc rpc;
  private final ClusterNodeRegistry nodeRegistry;
  private final IdeBrowserUseRegistry localRegistry;
  private final UUID localNodeId;
  private final Duration requestTimeout;

  public IdeBrowserUseClient(
      NodeRpc rpc,
      ClusterNodeRegistry nodeRegistry,
      IdeBrowserUseRegistry localRegistry,
      UUID localNodeId) {
    this(rpc, nodeRegistry, localRegistry, localNodeId, DEFAULT_REQUEST_TIMEOUT);
  }

  public IdeBrowserUseClient(
      NodeRpc rpc,
      ClusterNodeRegistry nodeRegistry,
      IdeBrowserUseRegistry localRegistry,
      UUID localNodeId,
      Duration requestTimeout) {
    this.rpc = Objects.requireNonNull(rpc, "rpc");
    this.nodeRegistry = Objects.requireNonNull(nodeRegistry, "nodeRegistry");
    this.localRegistry = Objects.requireNonNull(localRegistry, "localRegistry");
    this.localNodeId = Objects.requireNonNull(localNodeId, "localNodeId");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be positive");
    }
  }

  /** Requests a single-use open admission; ambiguous outcomes are never retried. */
  public IdeOpenAdmission.Result claimOpenIntent(IdeOpenAdmission.Request request) {
    if (isLocal(request.identity())) {
      return localRegistry.claimOpenIntent(request);
    }
    IdeOpenAdmission.Result result =
        call(request.identity().eventNodeId(), IdeNodeRpc.CLAIM_OPEN_INTENT, request);
    if (result == null || !request.candidateDaemonInstanceId().equals(result.daemonInstanceId())) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned a mismatched open admission");
    }
    return result;
  }

  public boolean findExactIntent(
      ConnectionIdentity identity,
      UUID browserSessionId,
      EnvironmentId environmentId,
      UUID viewId,
      UUID claimId) {
    return findExactIntent(identity, browserSessionId, environmentId, viewId, claimId, null);
  }

  /** Requires the event node's authenticated physical WebSocket user when one is supplied. */
  public boolean findExactIntent(
      ConnectionIdentity identity,
      UUID browserSessionId,
      EnvironmentId environmentId,
      UUID viewId,
      UUID claimId,
      UUID userId) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(browserSessionId, "browserSessionId");
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    Objects.requireNonNull(claimId, "claimId");
    if (isLocal(identity)) {
      return localRegistry
              .findExactIntent(identity, browserSessionId, environmentId, viewId, claimId)
              .isPresent()
          && (userId == null || localRegistry.userId(identity).filter(userId::equals).isPresent());
    }
    IdeBrowserUseIntentQuery query =
        IdeBrowserUseIntentQuery.of(
            identity,
            browserSessionId,
            environmentId,
            viewId,
            claimId,
            userId == null ? new UUID(0, 0) : userId);
    var reply = call(identity.eventNodeId(), IdeNodeRpc.FIND_EXACT_INTENT, query);
    if (reply == null) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned an invalid intent reply");
    }
    return reply.matched();
  }

  public Optional<IdeBrowserUse> activeBoundProofs(
      ConnectionIdentity identity, UUID browserSessionId) {
    return activeBoundProofs(identity, browserSessionId, null);
  }

  public Optional<IdeBrowserUse> activeBoundProofs(
      ConnectionIdentity identity, UUID browserSessionId, UUID userId) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(browserSessionId, "browserSessionId");
    if (isLocal(identity)) {
      if (userId != null && localRegistry.userId(identity).filter(userId::equals).isEmpty()) {
        return Optional.empty();
      }
      return localRegistry.activeBoundProofs(identity, browserSessionId);
    }
    IdeNodeRpc.ProofReply reply =
        call(
            identity.eventNodeId(),
            IdeNodeRpc.ACTIVE_BOUND_PROOFS,
            new IdeNodeRpc.ProofQuery(identity, browserSessionId));
    if (reply == null) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned an invalid usage proof");
    }
    if (!identity.equals(reply.identity()) || !browserSessionId.equals(reply.browserSessionId())) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned a mismatched usage proof");
    }
    if (!reply.present()) {
      return Optional.empty();
    }
    if (reply.userId() == null
        || reply.usage() == null
        || !browserSessionId.equals(reply.usage().browserSessionId())
        || (userId != null && !userId.equals(reply.userId()))) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned a mismatched usage proof");
    }
    return Optional.of(reply.usage());
  }

  /**
   * Returns active proofs together with the event node's authenticated physical-connection user.
   */
  public Optional<AuthenticatedBrowserUse> authenticatedBoundProofs(
      ConnectionIdentity identity, UUID browserSessionId) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(browserSessionId, "browserSessionId");
    if (isLocal(identity)) {
      Optional<UUID> registeredUser = localRegistry.userId(identity);
      if (registeredUser.isEmpty()) {
        return Optional.empty();
      }
      return localRegistry
          .activeBoundProofs(identity, browserSessionId)
          .map(usage -> new AuthenticatedBrowserUse(registeredUser.get(), usage));
    }
    IdeNodeRpc.ProofReply reply =
        call(
            identity.eventNodeId(),
            IdeNodeRpc.ACTIVE_BOUND_PROOFS,
            new IdeNodeRpc.ProofQuery(identity, browserSessionId));
    if (reply == null) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned an invalid usage proof");
    }
    if (!identity.equals(reply.identity()) || !browserSessionId.equals(reply.browserSessionId())) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned a mismatched usage proof");
    }
    if (!reply.present()) {
      return Optional.empty();
    }
    if (reply.userId() == null
        || reply.usage() == null
        || !browserSessionId.equals(reply.usage().browserSessionId())) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node returned an invalid usage proof");
    }
    return Optional.of(new AuthenticatedBrowserUse(reply.userId(), reply.usage()));
  }

  public record AuthenticatedBrowserUse(UUID userId, IdeBrowserUse usage) {
    public AuthenticatedBrowserUse {
      Objects.requireNonNull(userId, "userId");
      Objects.requireNonNull(usage, "usage");
    }
  }

  private boolean isLocal(ConnectionIdentity identity) {
    return identity.eventNodeId().equals(localNodeId);
  }

  private <Q, R> R call(UUID target, NodeRpc.Procedure<Q, R> procedure, Q request) {
    nodeRegistry
        .liveInternalOrigin(target)
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    "IDE_UNAVAILABLE", "browser event node has no live cluster lease"));
    try {
      return rpc.call(target, procedure, request, requestTimeout);
    } catch (NodeRpc.Failure failure) {
      throw mapFailure(failure);
    } catch (NodeRpc.Unavailable failure) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node is unavailable", failure);
    } catch (IOException failure) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "browser event node is unavailable", failure);
    }
  }

  private static DomainException mapFailure(NodeRpc.Failure failure) {
    String[] parts = failure.code().split(":", -1);
    if (parts.length == 4 && "domain".equals(parts[0])) {
      String code = parts[1];
      String reason = parts[2];
      String resource = parts[3];
      String message = failure.getMessage();
      return switch (code) {
        case "VALIDATION" -> reason.isEmpty()
            ? DomainException.validation(resource.isEmpty() ? "browserUse" : resource, message)
            : DomainException.validationReason(reason, message);
        case "NOT_FOUND" -> DomainException.notFound(
            resource.isEmpty() ? "browserUse" : resource, message);
        case "CONFLICT" -> DomainException.conflict(reason, message);
        case "UNAVAILABLE" -> DomainException.unavailable(reason, message);
        case "UNAUTHORIZED" -> DomainException.unavailable("IDE_UNAUTHORIZED", message);
        case "FORBIDDEN" -> DomainException.forbidden(reason, message);
        default -> DomainException.unavailable("IDE_UNAVAILABLE", message);
      };
    }
    return DomainException.unavailable(
        "IDE_UNAVAILABLE", "browser event node rejected the request");
  }
}
