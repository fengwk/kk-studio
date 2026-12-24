package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;

import java.util.UUID;

/** 按最新 Agent catalog 校验子 Agent 委派边并返回当前 Agent 分支设置。 */
class AgentBranchSettingsMaterializerTest {

  private static final UUID OWNER_ID = UUID.randomUUID();
  private static final UUID AGENT_ID = UUID.randomUUID();

  private AgentRepository agentRepository;
  private AgentBranchSettingsMaterializer materializer;

  @BeforeEach
  void setUp() {
    agentRepository = mock(AgentRepository.class);
    materializer = new AgentBranchSettingsMaterializer(agentRepository);
  }

  private void stub(String agentName) {
    when(agentRepository.getById(OWNER_ID, AGENT_ID))
        .thenReturn(
            Agent.builder()
                .id(AGENT_ID)
                .ownerUserId(OWNER_ID)
                .name(agentName)
                .driver("builtin")
                .build());
  }

  @Test
  void materializesCurrentAgentIdWithoutSnapshottingExecution() {
    stub("alpha");

    BranchSettings settings = materializer.materialize(OWNER_ID, AGENT_ID, "alpha");

    assertEquals(AGENT_ID, settings.agentId());
    assertNull(settings.execution());
  }

  @Test
  void rejectsMissingDeletedOrRenamedAgent() {
    when(agentRepository.getById(OWNER_ID, AGENT_ID)).thenReturn(null);
    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () -> materializer.materialize(OWNER_ID, AGENT_ID, "ghost"));
    assertTrue(missing.getMessage().contains("subagent is unavailable: ghost"));

    stub("alpha");
    assertThrows(
        IllegalArgumentException.class,
        () -> materializer.materialize(OWNER_ID, AGENT_ID, "renamed"));
    verifyNoInteractions(mock(AgentRepository.class));
  }
}
