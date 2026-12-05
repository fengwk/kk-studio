package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

class ChatSpaceRevocationsDelegationTest {
  private static final UUID SPACE_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID OWNER_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID ROOT_AGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final UUID PARENT_AGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000004");
  private static final UUID SUBAGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000005");
  private static final UUID OTHER_AGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000006");

  @Test
  void delegationRemovalMatchesOnlyFrozenOwnerParentAndSubagentEdge() {
    String childSource = childAuthorizationSource();

    assertTrue(
        ChatSpaceRevocations.dependsOnDelegation(
            childSource, OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID)));
    assertFalse(
        ChatSpaceRevocations.dependsOnDelegation(
            childSource, OWNER_ID, ROOT_AGENT_ID, List.of(SUBAGENT_ID)));
    assertFalse(
        ChatSpaceRevocations.dependsOnDelegation(
            childSource, OWNER_ID, PARENT_AGENT_ID, List.of(OTHER_AGENT_ID)));
    assertFalse(
        ChatSpaceRevocations.dependsOnDelegation(
            childSource, OTHER_AGENT_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID)));
    assertFalse(
        ChatSpaceRevocations.dependsOnDelegation(
            "{\"spaceId\":\"" + SPACE_ID + "\"}",
            OWNER_ID,
            PARENT_AGENT_ID,
            List.of(SUBAGENT_ID)));
  }

  @Test
  void archivingAnAgentMatchesEitherSideOfItsFrozenDelegationEdge() {
    String childSource = childAuthorizationSource();

    assertTrue(ChatSpaceRevocations.delegatesThroughAgent(childSource, OWNER_ID, PARENT_AGENT_ID));
    assertTrue(ChatSpaceRevocations.delegatesThroughAgent(childSource, OWNER_ID, SUBAGENT_ID));
    assertFalse(ChatSpaceRevocations.delegatesThroughAgent(childSource, OWNER_ID, OTHER_AGENT_ID));
    assertFalse(ChatSpaceRevocations.delegatesThroughAgent(childSource, OTHER_AGENT_ID, SUBAGENT_ID));
  }

  @Test
  void malformedDelegationCollectionFailsClosed() {
    assertThrows(
        IllegalStateException.class,
        () ->
            ChatSpaceRevocations.dependsOnDelegation(
                "{\"delegations\":{}}", OWNER_ID, PARENT_AGENT_ID, List.of(SUBAGENT_ID)));
  }

  private static String childAuthorizationSource() {
    return "{\"spaceId\":\""
        + SPACE_ID
        + "\",\"rootAuthorization\":\"{}\",\"parentTurnId\":\""
        + UUID.fromString("00000000-0000-0000-0000-000000000007")
        + "\",\"delegations\":[{\"ownerId\":\""
        + OWNER_ID
        + "\",\"parentAgentId\":\""
        + PARENT_AGENT_ID
        + "\",\"subagentId\":\""
        + SUBAGENT_ID
        + "\"}]}";
  }
}
