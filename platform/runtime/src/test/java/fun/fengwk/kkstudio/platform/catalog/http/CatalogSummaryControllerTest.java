package fun.fengwk.kkstudio.platform.catalog.http;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;

import java.util.List;
import java.util.UUID;

class CatalogSummaryControllerTest {

  private final UUID ownerUserId = UUID.randomUUID();
  private final StudioPrincipal principal =
      new StudioPrincipal(ownerUserId, "catalog-owner", StudioRole.USER);
  private final AgentService agentService = mock(AgentService.class);
  private final ModelService modelService = mock(ModelService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new CatalogSummaryController(agentService, modelService))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .build();

  @Test
  void agentSummariesAreOwnerScopedActiveAndUseLogicalModelNames() throws Exception {
    UUID modelId = UUID.randomUUID();
    AgentDTO active = agent("assistant", modelId, false);
    AgentDTO archived = agent("retired", modelId, true);
    when(agentService.listAgents(ownerUserId)).thenReturn(List.of(active, archived));
    when(modelService.listModels(ownerUserId)).thenReturn(List.of(model(modelId, "logical/model")));

    mvc.perform(
            get("/api/platform/agent-summaries")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(1)))
        .andExpect(jsonPath("$[0].name").value("assistant"))
        .andExpect(jsonPath("$[0].description").value("description"))
        .andExpect(jsonPath("$[0].driver").value("builtin"))
        .andExpect(jsonPath("$[0].modelName").value("logical/model"))
        .andExpect(jsonPath("$[0].variant").value("fast"));

    verify(agentService).listAgents(ownerUserId);
    verify(modelService).listModels(ownerUserId);
  }

  @Test
  void modelSummariesAreOwnerScoped() throws Exception {
    when(modelService.listModels(ownerUserId))
        .thenReturn(List.of(model(UUID.randomUUID(), "model-a")));

    mvc.perform(
            get("/api/platform/model-summaries")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(1)))
        .andExpect(jsonPath("$[0].name").value("model-a"))
        .andExpect(jsonPath("$[0].type").value("MODEL"))
        .andExpect(jsonPath("$[0].defaultVariant").value("default"))
        .andExpect(jsonPath("$[0].variantIds", hasSize(2)))
        .andExpect(jsonPath("$[0].variantIds[0]").value("default"))
        .andExpect(jsonPath("$[0].variantIds[1]").value("fast"));

    verify(modelService).listModels(ownerUserId);
  }

  private static AgentDTO agent(String name, UUID modelId, boolean archived) {
    AgentDTO agent = new AgentDTO();
    agent.setName(name);
    agent.setDescription("description");
    agent.setDriver("builtin");
    agent.setDefaultModelId(modelId);
    agent.setVariant("fast");
    agent.setArchived(archived);
    return agent;
  }

  private static ModelDTO model(UUID id, String name) {
    SingleModelDTO model = new SingleModelDTO();
    model.setId(id);
    model.setName(name);
    ModelConfigDTO config = new ModelConfigDTO();
    config.setDefaultVariant("default");
    config.setVariants(List.of(variant("default"), variant("fast")));
    model.setConfig(config);
    return model;
  }

  private static ModelVariantDTO variant(String id) {
    var variant = new ModelVariantDTO();
    variant.setId(id);
    return variant;
  }
}
