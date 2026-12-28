package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModel;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class HarnessThreadControllerLocalModelsTest extends HarnessThreadControllerTestSupport {
  @Test
  void listsConfiguredRuntimeAtAuthorizedPlacementAfterReadTransaction() throws Exception {
    authorize("local");
    var environment = EnvironmentId.of(id(4));
    var stamp = new HostStamp(environment, id(5));
    when(hostQueries.ready(environment)).thenReturn(Optional.of(stamp));
    when(hostQueries.localModels(stamp, "codex", "/session/work"))
        .thenReturn(
            LocalModelList.newBuilder()
                .setKind(LocalModelList.Kind.OK)
                .addModels(
                    LocalModel.newBuilder()
                        .setId("model")
                        .setDisplayName("Model")
                        .setProviderId("provider")
                        .addEffortLevels("low")
                        .addEffortLevels("high")
                        .setDefaultEffort("high")
                        .setIsDefault(true))
                .build());

    mockMvc
        .perform(request())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("OK"))
        .andExpect(jsonPath("$.detail").value(nullValue()))
        .andExpect(jsonPath("$.models[0].id").value("model"))
        .andExpect(jsonPath("$.models[0].displayName").value("Model"))
        .andExpect(jsonPath("$.models[0].providerId").value("provider"))
        .andExpect(jsonPath("$.models[0].providerName").value(nullValue()))
        .andExpect(jsonPath("$.models[0].effortLevels[0]").value("low"))
        .andExpect(jsonPath("$.models[0].effortLevels[1]").value("high"))
        .andExpect(jsonPath("$.models[0].defaultEffort").value("high"))
        .andExpect(jsonPath("$.models[0].isDefault").value(true))
        .andExpect(jsonPath("$.models[0].disabledReason").value(nullValue()));
    var order = inOrder(transactionManager, hostQueries);
    order.verify(transactionManager).commit(any());
    order.verify(hostQueries).ready(environment);
    order.verify(hostQueries).localModels(stamp, "codex", "/session/work");
  }

  @Test
  void deniesWithoutSendAndUseGrantBeforeReadingAgentOrHost() throws Exception {
    when(turnAuthorization.readStartGrant(PRINCIPAL.userId(), id(1), id(2)))
        .thenReturn(Optional.empty());
    mockMvc.perform(request()).andExpect(status().isNotFound());
    verifyNoInteractions(catalogAgents, hostQueries);
  }

  @Test
  void rejectsNonLocalAgentWithoutQueryingHost() throws Exception {
    authorize("builtin");
    mockMvc.perform(request()).andExpect(status().isBadRequest());
    verifyNoInteractions(hostQueries);
  }

  @Test
  void reportsUnavailableWhenEnvironmentHasNoReadyOwner() throws Exception {
    authorize("local");
    mockMvc
        .perform(request())
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("HOST_PREPARATION_UNAVAILABLE"));
  }

  private void authorize(String driver) {
    when(turnAuthorization.readStartGrant(PRINCIPAL.userId(), id(1), id(2)))
        .thenReturn(
            Optional.of(
                new Grant(
                    id(3),
                    new TurnIdentity.Placement(id(4), new UUID(0L, 998L), "/session/work"),
                    new UUID(0L, 999L))));
    Agent agent =
        Agent.builder()
            .id(id(2))
            .ownerUserId(id(3))
            .name("Local")
            .config(
                driver.equals("local")
                    ? new AgentConfig.Local(id(4), "codex", null, null, null, List.of())
                    : new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    when(catalogAgents.readCurrentAgent(id(2), id(3)))
        .thenReturn(new AgentRuntime(agent, null, null, List.of(), null));
  }

  private static MockHttpServletRequestBuilder request() {
    return get("/api/harness/threads/{threadId}/local-models", id(1)).param("agentId", idText(2));
  }
}
