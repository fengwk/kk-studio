package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.List;

class ChatSpaceRevocationsDelegationTest {
  private static final Long SPACE_ID = ChatSpaceTestIds.nextId();
  private static final Long OWNER_ID = ChatSpaceTestIds.nextId();
  private static final Long ACTOR_ID = ChatSpaceTestIds.nextId();
  private static final Long OTHER_USER_ID = ChatSpaceTestIds.nextId();
  private static final Long ROOT_AGENT_ID = ChatSpaceTestIds.nextId();
  private static final Long PARENT_AGENT_ID = ChatSpaceTestIds.nextId();
  private static final Long SUBAGENT_ID = ChatSpaceTestIds.nextId();
  private static final Long OTHER_AGENT_ID = ChatSpaceTestIds.nextId();
  private static final Long ENVIRONMENT_ID = ChatSpaceTestIds.nextId();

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
            ChatSpaceTestIds.nextId(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(ChatSpaceTestIds.nextId(), OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID, SUBAGENT_ID),
            0);
    var sibling =
        new TurnIdentity(
            ChatSpaceTestIds.nextId(),
            ACTOR_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(OTHER_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(ROOT_AGENT_ID, PARENT_AGENT_ID),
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
            ChatSpaceTestIds.nextId(),
            OTHER_USER_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(),
            0);
    var ownerActor =
        new TurnIdentity(
            ChatSpaceTestIds.nextId(),
            OWNER_ID,
            SPACE_ID,
            new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
            placement(OWNER_ID),
            List.of(),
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
                ChatSpaceTestIds.nextId(), null, OWNER_ID, List.of(), List.of(ENVIRONMENT_ID))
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
        RevokedDependencies.space(
                ChatSpaceTestIds.nextId(), ACTOR_ID, OWNER_ID, List.of(), List.of())
            .matches(child));
  }

  private static TurnIdentity ownerActor() {
    return new TurnIdentity(
        ChatSpaceTestIds.nextId(),
        OWNER_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(),
        0);
  }

  private static TurnIdentity rootIdentity() {
    return new TurnIdentity(
        ChatSpaceTestIds.nextId(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(ROOT_AGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(),
        0);
  }

  private static TurnIdentity childIdentity() {
    return new TurnIdentity(
        ChatSpaceTestIds.nextId(),
        ACTOR_ID,
        SPACE_ID,
        new TurnIdentity.AgentRef(SUBAGENT_ID, OWNER_ID, "builtin"),
        placement(OWNER_ID),
        List.of(ROOT_AGENT_ID, PARENT_AGENT_ID),
        0);
  }

  private static TurnIdentity.Placement placement(Long owner) {
    return new TurnIdentity.Placement(ENVIRONMENT_ID, owner, "/work");
  }
}
