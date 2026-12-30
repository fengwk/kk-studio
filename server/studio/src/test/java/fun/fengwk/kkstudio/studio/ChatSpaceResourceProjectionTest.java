package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceMemberDTO;

import java.util.List;

class ChatSpaceResourceProjectionTest {
  private final ChatSpaceService spaces = mock(ChatSpaceService.class);
  private final AgentShareService agentShares = mock(AgentShareService.class);
  private final EnvironmentShareService environmentShares = mock(EnvironmentShareService.class);
  private final AgentRepository catalog = mock(AgentRepository.class);
  private final SpaceDirectoryInputs inputs = mock(SpaceDirectoryInputs.class);
  private final EnvironmentService environments = mock(EnvironmentService.class);
  private final AgentService agents = mock(AgentService.class);
  private final ChatSpaceShares shares =
      new ChatSpaceShares(inputs, agentShares, environmentShares, catalog);
  private final ChatSpaceResourceProjection resources =
      new ChatSpaceResourceProjection(spaces, shares, inputs, environments, agents);

  @Test
  void usesCurrentRecipientsGrantsAndHidesLocalBindingsWithoutEnvironmentAccess() {
    when(agentShares.borrowedIds(1L)).thenReturn(List.of(4L, 5L));
    when(environmentShares.borrowedIds(1L)).thenReturn(List.of(6L));
    when(inputs.environments(1L, List.of(6L)))
        .thenReturn(List.of(new SpaceDirectoryInputs.Environment(6L, "visible", 3L)));
    var keys =
        List.of(
            new AgentSharedProjection.Key(1L, 2L),
            new AgentSharedProjection.Key(3L, 4L),
            new AgentSharedProjection.Key(3L, 5L));
    when(inputs.agentCandidates(1L, List.of(4L, 5L))).thenReturn(keys);
    when(agents.sharedProjections(keys))
        .thenReturn(
            List.of(
                new AgentSharedProjection(1L, 2L, "own", null, "builtin", null, null, null, null),
                new AgentSharedProjection(
                    3L, 4L, "borrowed", null, "builtin", null, null, null, null),
                new AgentSharedProjection(
                    3L, 5L, "bound", null, "local", 7L, "runtime", "private", true)));
    when(catalog.getById(1L, 2L))
        .thenReturn(Agent.builder().config(AgentConfig.Builtin.builder().build()).build());
    when(catalog.getById(3L, 4L))
        .thenReturn(
            Agent.builder()
                .config(AgentConfig.Builtin.builder().tools(List.of(BuiltinTools.SHELL)).build())
                .cliPermissions(List.of("READ", "SHARE"))
                .build());
    when(agentShares.effectiveCliPermissions(1L, 4L)).thenReturn(List.of("SHARE"), List.of("READ"));
    var result = resources.agents(1L);
    verifyNoInteractions(spaces);
    assertEquals(result, resources.agents(1L, 8L));
    verify(spaces).requireMember(1L, 8L);
    assertEquals(2, result.size());
    assertEquals(false, result.getFirst().cliAvailable());
    var borrowed = result.getLast();
    assertEquals(3L, borrowed.ownerId());
    assertEquals(true, borrowed.cliAvailable());
    assertEquals(List.of("READ", "SHARE"), borrowed.cliPermissions());
    assertEquals(false, shares.canReadWithCli(1L, keys.getFirst()));
    assertEquals(false, shares.canReadWithCli(1L, keys.get(1)));
    assertEquals(true, shares.canReadWithCli(1L, keys.get(1)));
  }

  @Test
  void resolvesUsernamesInOneBatchWithoutReorderingMembers() {
    when(spaces.members(1L, 2L))
        .thenReturn(List.of(new ChatSpaceService.Member(1L), new ChatSpaceService.Member(3L)));
    when(inputs.usersByIds(List.of(1L, 3L)))
        .thenReturn(
            List.of(
                new SpaceDirectoryInputs.User(3L, "alice"),
                new SpaceDirectoryInputs.User(1L, "bob")));

    assertEquals(
        List.of(new ChatSpaceMemberDTO(1L, "bob"), new ChatSpaceMemberDTO(3L, "alice")),
        resources.members(1L, 2L));
    verify(inputs).usersByIds(List.of(1L, 3L));
    verifyNoMoreInteractions(inputs);
  }

  @Test
  void membershipDenialStopsEachReadBeforePlatformLookup() {
    var denied = ChatSpaceService.notFound();
    when(spaces.members(1L, 2L)).thenThrow(denied);
    when(spaces.requireMember(1L, 2L)).thenThrow(denied);

    assertSame(denied, assertThrows(DomainException.class, () -> resources.members(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.userDirectory(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.environments(1L, 2L)));
    assertSame(denied, assertThrows(DomainException.class, () -> resources.agents(1L, 2L)));
    verifyNoInteractions(inputs, environments, agents, agentShares, environmentShares, catalog);
  }
}
