package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.List;

class ChatSpaceRevocationsDelegationTest {
  private static final Long SPACE_ID = nextId();
  private static final Long OWNER_ID = nextId();
  private static final Long ACTOR_ID = nextId();
  private static final Long OTHER_USER_ID = nextId();
  private static final Long ROOT_AGENT_ID = nextId();
  private static final Long PARENT_AGENT_ID = nextId();
  private static final Long SUBAGENT_ID = nextId();
  private static final Long OTHER_AGENT_ID = nextId();
  private static final Long ENVIRONMENT_ID = nextId();

  @Test
  void delegationRemovalMatchesOnlyFrozenOwnerParentAndSubagentEdge() {
    var child = childIdentity();
    assertTrue(
        RevokedDependencies.delegation(OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID))
            .matches(child));
    assertFalse(
        RevokedDependencies.delegation(OWNER_ID, ROOT_AGENT_ID, List.of(SUBAGENT_ID))
            .matches(child));
    assertFalse(
        RevokedDependencies.delegation(OWNER_ID, PARENT_AGENT_ID, List.of(OTHER_AGENT_ID))
            .matches(child));
    assertFalse(
        RevokedDependencies.delegation(OTHER_AGENT_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID))
            .matches(child));
    assertFalse(
        RevokedDependencies.delegation(OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID))
            .matches(rootIdentity()));
  }

  @Test
  void delegationRemovalOnlyMatchesTheAffectedChain() {
    var revoked = RevokedDependencies.delegation(OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID));
    var descendant =
        new TurnIdentity(
            nextId(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(nextId(), OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID, SUBAGENT_ID));
    var sibling =
        new TurnIdentity(
            nextId(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(OTHER_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID));
    assertTrue(revoked.matches(descendant));
    assertFalse(revoked.matches(sibling));
  }

  @Test
  void deletingAnAgentMatchesAnyAgentInItsFrozenChain() {
    var child = childIdentity();
    assertTrue(RevokedDependencies.asset(false, ROOT_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, PARENT_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, SUBAGENT_ID).matches(child));
    assertFalse(RevokedDependencies.asset(false, OTHER_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, ROOT_AGENT_ID).matches(rootIdentity()));
    assertFalse(RevokedDependencies.asset(false, PARENT_AGENT_ID).matches(rootIdentity()));
  }

  @Test
  void remoteEnvironmentDeletionMatchesTheAffectedEnvironment() {
    var deleted = RevokedDependencies.asset(true, ENVIRONMENT_ID);
    assertTrue(deleted.matchesRemoteEnvironment(childIdentity(), ENVIRONMENT_ID));
    assertFalse(deleted.matchesRemoteEnvironment(childIdentity(), OTHER_AGENT_ID));
  }

  @Test
  void accountRevocationMatchCurrentIdentityFields() {
    var child = childIdentity();
    assertTrue(RevokedDependencies.account(ACTOR_ID, List.of()).matches(child));
    assertTrue(RevokedDependencies.account(OWNER_ID, List.of()).matches(child));
    assertFalse(RevokedDependencies.account(OTHER_USER_ID, List.of()).matches(child));
  }

  private static TurnIdentity rootIdentity() {
    return new TurnIdentity(
        nextId(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of());
  }

  private static TurnIdentity childIdentity() {
    return new TurnIdentity(
        nextId(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(SUBAGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(ROOT_AGENT_ID, PARENT_AGENT_ID));
  }

  private static TurnIdentity.Placement placement(Long owner) {
    return new TurnIdentity.Placement(ENVIRONMENT_ID, owner, "/work");
  }
}
