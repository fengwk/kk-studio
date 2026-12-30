package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.List;

class ChatSpaceResourceProjectionTest {
  private final ChatSpaceService spaces = mock(ChatSpaceService.class);
  private final ChatSpaceShares shares = mock(ChatSpaceShares.class);
  private final SpaceDirectoryInputs inputs = mock(SpaceDirectoryInputs.class);
  private final EnvironmentService environments = mock(EnvironmentService.class);
  private final AgentService agents = mock(AgentService.class);
  private final ChatSpaceResourceProjection resources =
      new ChatSpaceResourceProjection(spaces, shares, inputs, environments, agents);

  @Test
  void resolvesUsernamesInOneBatchWithoutReorderingMembers() {
    when(spaces.members(1L, 2L))
        .thenReturn(
            List.of(
                new ChatSpaceService.Member(1L, Role.OWNER),
                new ChatSpaceService.Member(3L, Role.MEMBER)));
    when(inputs.usersByIds(List.of(1L, 3L)))
        .thenReturn(
            List.of(
                new SpaceDirectoryInputs.User(3L, "alice"),
                new SpaceDirectoryInputs.User(1L, "bob")));

    assertEquals(
        List.of(
            new ChatSpaceMemberDTO(1L, Role.OWNER, "bob"),
            new ChatSpaceMemberDTO(3L, Role.MEMBER, "alice")),
        resources.members(1L, 2L));
    verify(inputs).usersByIds(List.of(1L, 3L));
    verifyNoMoreInteractions(inputs);
  }

  @Test
  void membershipDenialStopsEachReadBeforePlatformLookup() {
    var denied = ChatSpaceService.notFound();
    when(spaces.members(1L, 2L)).thenThrow(denied);
    when(spaces.requireMember(1L, 2L)).thenThrow(denied);
    when(shares.sharedEnvironments(1L, 2L)).thenThrow(denied);
    when(shares.sharedAgents(1L, 2L)).thenThrow(denied);

    assertSame(denied, assertThrows(DomainException.class, () -> resources.members(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.userDirectory(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.environments(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.agents(1L, 2L)));
    verifyNoInteractions(inputs, environments, agents);
  }
}
