package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.List;
import java.util.UUID;

/** The grants invalidated by one product mutation, independent of execution kind. */
public record RevokedDependencies(
    @Nullable UUID account,
    @Nullable UUID space,
    @Nullable UUID member,
    List<UUID> agentAssets,
    List<UUID> environmentAssets,
    @Nullable UUID shareOwner,
    List<UUID> agentShares,
    List<UUID> environmentShares,
    List<ChatSpaceAccess.Delegation> edges) {

  public static RevokedDependencies account(UUID user, List<UUID> environments) {
    return new RevokedDependencies(
        user, null, null, List.of(), environments, null, List.of(), List.of(), List.of());
  }

  public static RevokedDependencies asset(boolean environment, UUID asset) {
    return new RevokedDependencies(
        null,
        null,
        null,
        environment ? List.of() : List.of(asset),
        environment ? List.of(asset) : List.of(),
        null,
        List.of(),
        List.of(),
        List.of());
  }

  public static RevokedDependencies space(
      UUID space,
      @Nullable UUID member,
      UUID shareOwner,
      List<UUID> agents,
      List<UUID> environments) {
    return new RevokedDependencies(
        null, space, member, List.of(), List.of(), shareOwner, agents, environments, List.of());
  }

  public static RevokedDependencies delegation(UUID owner, UUID parent, List<UUID> children) {
    return new RevokedDependencies(
        null,
        null,
        null,
        List.of(),
        List.of(),
        null,
        List.of(),
        List.of(),
        children.stream()
            .map(child -> new ChatSpaceAccess.Delegation(owner, parent, child))
            .toList());
  }

  public @Nullable UUID actor() {
    return account != null ? account : member;
  }

  public boolean matches(TurnIdentity identity) {
    if (identity.actorId().equals(account)
        || identity.agent().ownerId().equals(account)
        || agentAssets.contains(identity.agent().agentId())
        || (identity.placement() != null
            && environmentAssets.contains(identity.placement().environmentId()))) {
      return true;
    }
    if (space == null && edges.isEmpty() && agentAssets.isEmpty()) {
      return false;
    }
    JsonNode source = source(identity);
    if (space != null && same(source, "spaceId", space) && identity.actorId().equals(member)) {
      return true;
    }
    JsonNode chain = source.path("delegations");
    if (!chain.isMissingNode() && !chain.isArray()) {
      throw new IllegalStateException("frozen delegation authorization must contain an array");
    }
    for (JsonNode edge : chain) {
      if (agentAssets.stream()
              .anyMatch(id -> same(edge, "parentAgentId", id) || same(edge, "subagentId", id))
          || edges.stream()
              .anyMatch(
                  e ->
                      same(edge, "ownerId", e.ownerId())
                          && same(edge, "parentAgentId", e.parentAgentId())
                          && same(edge, "subagentId", e.subagentId()))) {
        return true;
      }
    }
    if (space == null || !same(source, "spaceId", space)) {
      return false;
    }
    var root =
        chain.isArray()
            ? HarnessJson.STRICT.readTree(source.path("rootAuthorization").asText())
            : source;
    return matchesShare(root.path("agent"), agentShares)
        || matchesShare(root.path("environment"), environmentShares);
  }

  public boolean matchesExecution(TurnIdentity identity, ExecutionExitFact fact) {
    return fact.kind() == ExecutionExitKind.REMOTE
        && matchesRemoteTarget(identity, fact.environmentId().value());
  }

  public boolean matchesRemoteTarget(TurnIdentity identity, UUID environmentId) {
    return environmentAssets.contains(environmentId)
        || (environmentShares.contains(environmentId)
            && !identity.actorId().equals(shareOwner)
            && same(source(identity), "spaceId", space));
  }

  private boolean matchesShare(JsonNode grant, List<UUID> ids) {
    return !ids.isEmpty()
        && "SHARED".equals(grant.path("source").asText())
        && same(grant, "ownerId", shareOwner)
        && ids.stream().anyMatch(id -> same(grant.path("asset"), "id", id));
  }

  public static JsonNode source(TurnIdentity identity) {
    String source = identity.authorizationSource();
    // Harness also accepts opaque non-product sources. These grant no space or delegation.
    return source.stripLeading().startsWith("{")
        ? HarnessJson.STRICT.readTree(source)
        : HarnessJson.STRICT.createObjectNode();
  }

  private static boolean same(JsonNode node, String field, @Nullable UUID id) {
    return id != null && id.toString().equals(node.path(field).asText());
  }
}
