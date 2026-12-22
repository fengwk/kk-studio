package fun.fengwk.kkstudio.platform.catalog.http;

import lombok.AllArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentSummaryDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelSummaryDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Narrow catalog views for non-administrative workspace selection. */
@AllArgsConstructor
@RestController
public class CatalogSummaryController {

  private final AgentService agentService;
  private final ModelService modelService;

  @GetMapping("/api/platform/agent-summaries")
  public List<AgentSummaryDTO> listAgentSummaries(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    UUID owner = principal.userId();
    Map<UUID, String> modelNames =
        modelService.listModels(owner).stream()
            .collect(Collectors.toMap(ModelDTO::getId, ModelDTO::getName));
    return agentService.listAgents(owner).stream()
        .map(
            agent ->
                new AgentSummaryDTO(
                    agent.getName(),
                    agent.getDescription(),
                    agent.getDriver(),
                    modelNames.get(agent.getDefaultModelId()),
                    agent.getVariant(),
                    agent.getId().toString(),
                    agent.getEnvironmentId() == null ? null : agent.getEnvironmentId().toString(),
                    agent.getEnvironmentName(),
                    agent.getEnvironmentReady(),
                    agent.getLastModel()))
        .toList();
  }

  @GetMapping("/api/platform/model-summaries")
  public List<ModelSummaryDTO> listModelSummaries(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    return modelService.listModels(principal.userId()).stream()
        .map(CatalogSummaryController::toSummary)
        .toList();
  }

  private static ModelSummaryDTO toSummary(ModelDTO model) {
    var config = model.getConfig();
    return new ModelSummaryDTO(
        model.getName(),
        model instanceof ModelGroupDTO ? "GROUP" : "MODEL",
        config == null ? null : config.getDefaultVariant(),
        config == null || config.getVariants() == null
            ? List.of()
            : config.getVariants().stream().map(ModelVariantDTO::getId).toList());
  }
}
