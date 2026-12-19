package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.platform.orchestration.RevokedDependencies;

import java.util.List;
import java.util.UUID;

class ChatSpaceRevocationsDelegationTest {
  private static final UUID SPACE_ID = UUID.randomUUID();
  private static final UUID OWNER_ID = UUID.randomUUID();
  private static final UUID ROOT_AGENT_ID = UUID.randomUUID();
  private static final UUID PARENT_AGENT_ID = UUID.randomUUID();
  private static final UUID SUBAGENT_ID = UUID.randomUUID();
  private static final UUID OTHER_AGENT_ID = UUID.randomUUID();

  @Test
  void delegationRemovalMatchesOnlyFrozenOwnerParentAndSubagentEdge() {
    var child = childIdentity(childAuthorizationSource());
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
            .matches(childIdentity("{\"spaceId\":\"" + SPACE_ID + "\"}")));
  }

  @Test
  void archivingAnAgentMatchesEitherSideOfItsFrozenDelegationEdge() {
    var child = childIdentity(childAuthorizationSource());
    assertTrue(RevokedDependencies.asset(false, PARENT_AGENT_ID).matches(child));
    assertTrue(RevokedDependencies.asset(false, SUBAGENT_ID).matches(child));
    assertFalse(RevokedDependencies.asset(false, OTHER_AGENT_ID).matches(child));
  }

  @Test
  void malformedDelegationCollectionFailsClosed() {
    assertThrows(
        IllegalStateException.class,
        () ->
            RevokedDependencies.delegation(OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID))
                .matches(childIdentity("{\"delegations\":{}}")));
  }

  private static TurnIdentity childIdentity(String source) {
    return new TurnIdentity(
        UUID.randomUUID(),
        UUID.randomUUID(),
        new TurnIdentity.AgentSnapshot(
            ROOT_AGENT_ID,
            OWNER_ID,
            "1",
            "builtin",
            new BranchSettings("agent", new ExecutionSelection("builtin", "{}")),
            "{}"),
        null,
        source,
        UUID.randomUUID(),
        0);
  }

  private static String childAuthorizationSource() {
    return """
        {"spaceId":"%s","rootAuthorization":"{}","parentTurnId":"%s",
        "delegations":[{"ownerId":"%s","parentAgentId":"%s","subagentId":"%s"}]}
        """
        .formatted(SPACE_ID, UUID.randomUUID(), OWNER_ID, PARENT_AGENT_ID, SUBAGENT_ID);
  }
}
