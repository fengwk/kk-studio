package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.List;
import java.util.UUID;

class ChatSpaceRevocationsDelegationTest {
  private static final UUID SPACE_ID = UUID.randomUUID();
  private static final UUID OWNER_ID = UUID.randomUUID();
  private static final UUID ACTOR_ID = UUID.randomUUID();
  private static final UUID OTHER_USER_ID = UUID.randomUUID();
  private static final UUID ROOT_AGENT_ID = UUID.randomUUID();
  private static final UUID PARENT_AGENT_ID = UUID.randomUUID();
  private static final UUID SUBAGENT_ID = UUID.randomUUID();
  private static final UUID OTHER_AGENT_ID = UUID.randomUUID();
  private static final UUID ENVIRONMENT_ID = UUID.randomUUID();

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
            UUID.randomUUID(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(UUID.randomUUID(), OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID, SUBAGENT_ID),
            UUID.randomUUID(),
            0);
    var sibling =
        new TurnIdentity(
            UUID.randomUUID(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(OTHER_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID),
            UUID.randomUUID(),
            0);
    assertTrue(revoked.matches(descendant));
    assertFalse(revoked.matches(sibling));
  }

  @Test
  void archivingAnAgentMatchesAnyAgentInItsFrozenChain() {
    var child = childIdentity();
    assertTrue(RevokedDependencies.asset(false, ROOT_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, PARENT_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, SUBAGENT_ID).matches(child));
    assertFalse(RevokedDependencies.asset(false, OTHER_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, ROOT_AGENT_ID).matches(rootIdentity()));
    assertFalse(RevokedDependencies.asset(false, PARENT_AGENT_ID).matches(rootIdentity()));
  }

  @Test
  void sharedRevocationMatchesOnlySharedUseAndOwnedUseIsUnaffected() {
    var sharedActor =
        new TurnIdentity(
            UUID.randomUUID(),
            OTHER_USER_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(),
            UUID.randomUUID(),
            0);
    var ownerActor =
        new TurnIdentity(
            UUID.randomUUID(),
            OWNER_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(),
            UUID.randomUUID(),
            0);
    var sharedAgent =
        RevokedDependencies.space(SPACE_ID, null, OWNER_ID, List.of(ROOT_AGENT_ID), List.of());
    var sharedEnvironment =
        RevokedDependencies.space(SPACE_ID, null, OWNER_ID, List.of(), List.of(ENVIRONMENT_ID));

    assertTrue(sharedAgent.matches(sharedActor));
    assertTrue(sharedAgent.matches(childIdentity()));
    assertFalse(sharedAgent.matches(ownerActor));
    assertTrue(sharedEnvironment.matches(sharedActor));
    assertTrue(sharedEnvironment.matches(childIdentity()));
    assertFalse(sharedEnvironment.matches(ownerActor));
    assertFalse(
        RevokedDependencies.space(
                SPACE_ID, null, OTHER_USER_ID, List.of(ROOT_AGENT_ID), List.of(ENVIRONMENT_ID))
            .matches(sharedActor));
  }

  @Test
  void remoteEnvironmentRevocationMatchesSharedUseInTheFrozenSpace() {
    var identity = childIdentity();
    assertTrue(
        RevokedDependencies.asset(true, ENVIRONMENT_ID)
            .matchesRemoteEnvironment(identity, ENVIRONMENT_ID));
    var share =
        RevokedDependencies.space(SPACE_ID, null, OWNER_ID, List.of(), List.of(ENVIRONMENT_ID));
    assertTrue(share.matchesRemoteEnvironment(identity, ENVIRONMENT_ID));
    assertFalse(share.matchesRemoteEnvironment(ownerActor(), ENVIRONMENT_ID));
    assertFalse(share.matchesRemoteEnvironment(identity, OTHER_AGENT_ID));
    assertFalse(
        RevokedDependencies.space(
                UUID.randomUUID(), null, OWNER_ID, List.of(), List.of(ENVIRONMENT_ID))
            .matchesRemoteEnvironment(identity, ENVIRONMENT_ID));
  }

  @Test
  void accountAndMemberRevocationMatchCurrentIdentityFields() {
    var child = childIdentity();
    assertTrue(RevokedDependencies.account(ACTOR_ID, List.of()).matches(child));
    assertTrue(RevokedDependencies.account(OWNER_ID, List.of()).matches(child));
    assertFalse(RevokedDependencies.account(OTHER_USER_ID, List.of()).matches(child));
    assertTrue(
        RevokedDependencies.space(SPACE_ID, ACTOR_ID, OWNER_ID, List.of(), List.of())
            .matches(child));
    assertFalse(
        RevokedDependencies.space(UUID.randomUUID(), ACTOR_ID, OWNER_ID, List.of(), List.of())
            .matches(child));
  }

  private static TurnIdentity ownerActor() {
    return new TurnIdentity(
        UUID.randomUUID(),
        OWNER_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(),
        UUID.randomUUID(),
        0);
  }

  private static TurnIdentity rootIdentity() {
    return new TurnIdentity(
        UUID.randomUUID(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(),
        UUID.randomUUID(),
        0);
  }

  private static TurnIdentity childIdentity() {
    return new TurnIdentity(
        UUID.randomUUID(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(SUBAGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(ROOT_AGENT_ID, PARENT_AGENT_ID),
        UUID.randomUUID(),
        0);
  }

  private static TurnIdentity.Placement placement(UUID owner) {
    return new TurnIdentity.Placement(ENVIRONMENT_ID, owner, "/work");
  }
}
