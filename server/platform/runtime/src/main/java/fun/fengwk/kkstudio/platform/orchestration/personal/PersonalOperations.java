package fun.fengwk.kkstudio.platform.orchestration.personal;

import static fun.fengwk.kkstudio.platform.orchestration.personal.PersonalCatalogService.owned;
import static fun.fengwk.kkstudio.platform.orchestration.personal.PersonalCommand.require;

import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.platform.orchestration.personal.PersonalCommand.Input;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

@Component
final class PersonalOperations {
  private final ObjectMapper json;
  private final AgentService agents;
  private final SkillPackageService packages;
  private final McpServerService mcp;
  private final EnvironmentHostQueries hosts;
  private final EnvironmentSkillSync skills;
  private final EnvironmentService environments;
  private final ProviderService providers;
  private final ModelService models;
  private final PluginManagementService plugins;
  private final PersonalCatalogService catalog;
  private final PersonalApprovalService approvals;

  PersonalOperations(
      ObjectMapper json,
      AgentService agents,
      SkillPackageService packages,
      McpServerService mcp,
      EnvironmentHostQueries hosts,
      EnvironmentSkillSync skills,
      EnvironmentService environments,
      ProviderService providers,
      ModelService models,
      PluginManagementService plugins,
      PersonalCatalogService catalog,
      PersonalApprovalService approvals) {
    this.approvals = approvals;
    this.json = json;
    this.agents = agents;
    this.packages = packages;
    this.mcp = mcp;
    this.hosts = hosts;
    this.skills = skills;
    this.environments = environments;
    this.providers = providers;
    this.models = models;
    this.plugins = plugins;
    this.catalog = catalog;
  }

  private Operation command(String name, Function<Input, Object> action) {
    return new PersonalCommand("user." + name, json, action);
  }

  @Bean
  Operation personalAgentList() {
    return command("agent.list", i -> agents.listAgents(i.owner()));
  }

  @Bean
  Operation personalAgentShow() {
    return command("agent.show", i -> owned(agents.listAgents(i.owner()), AgentDTO::getId, i.id()));
  }

  @Bean
  Operation personalAgentCreate() {
    return command(
        "agent.create", i -> agents.createAgent(i.owner(), i.body(AgentCreateDTO.class)));
  }

  @Bean
  Operation personalAgentEdit() {
    return command(
        "agent.edit",
        i -> {
          if (i.id().equals(i.agent()) || i.data().has("cliPermissions")) {
            return confirmation(i);
          }
          var update = i.update(AgentUpdateDTO.class);
          var current = owned(agents.listAgents(i.owner()), AgentDTO::getId, i.id());
          if (current.getVersion() != i.version()) {
            throw DomainException.versionConflict("agent", i.version(), current.getVersion());
          }
          // Omitted permissions must not grant the DTO default READ on replacement.
          update.setCliPermissions(current.getCliPermissions());
          return agents.updateAgent(i.owner(), i.id(), update);
        });
  }

  @Bean
  Operation personalAgentDelete() {
    return command(
        "agent.delete", i -> i.id().equals(i.agent()) ? confirmation(i) : approvals.execute(i));
  }

  @Bean
  Operation personalAgentShare(AgentShareService shares) {
    return command(
        "agent.share",
        i -> {
          shares.share(i.owner(), i.id(), i.user());
          return Map.of("shared", true);
        });
  }

  @Bean
  Operation personalAgentUnshare(AgentShareService shares) {
    return command(
        "agent.unshare",
        i -> {
          shares.unshare(i.owner(), i.id(), i.user());
          return Map.of("shared", false);
        });
  }

  @Bean
  Operation personalEnvironmentUnshare(EnvironmentShareService shares) {
    return command(
        "environment.unshare",
        i -> {
          shares.unshare(i.owner(), i.id(), i.user());
          return Map.of("shared", false);
        });
  }

  @Bean
  Operation personalEnvironmentList() {
    return command("environment.list", i -> environments.list(i.owner()));
  }

  @Bean
  Operation personalEnvironmentShow() {
    return command("environment.show", i -> environments.get(i.owner(), EnvironmentId.of(i.id())));
  }

  @Bean
  Operation personalEnvironmentCreate() {
    return command(
        "environment.create",
        i -> environments.create(i.owner(), i.body(EnvironmentCreateDTO.class)));
  }

  @Bean
  Operation personalEnvironmentEdit() {
    return command(
        "environment.edit",
        i ->
            environments.update(
                i.owner(), EnvironmentId.of(i.id()), i.update(EnvironmentUpdateDTO.class)));
  }

  @Bean
  Operation personalEnvironmentDelete() {
    return command("environment.delete", approvals::execute);
  }

  @Bean
  Operation personalEnvironmentShare() {
    return command("environment.share", approvals::execute);
  }

  @Bean
  Operation personalEnvironmentLogs() {
    return command(
        "environment.logs", i -> environments.listEvents(i.owner(), EnvironmentId.of(i.id())));
  }

  @Bean
  Operation personalEnvironmentSync() {
    return command(
        "environment.sync",
        i -> {
          var id = EnvironmentId.of(i.id());
          environments.get(i.owner(), id);
          var host =
              hosts
                  .ready(id)
                  .orElseThrow(
                      () -> EnvironmentHostQueries.unavailable("Environment is not READY"));
          return skills.sync(host);
        });
  }

  @Bean
  Operation personalMcpList() {
    return command("mcp.list", i -> mcp.list(i.owner()));
  }

  @Bean
  Operation personalMcpShow() {
    return command("mcp.show", i -> mcp.get(i.owner(), i.id()));
  }

  @Bean
  Operation personalMcpCreate() {
    return command(
        "mcp.create",
        i -> {
          i.data().putNull("secretPatch");
          return mcp.create(i.owner(), i.body(McpServerCreateDTO.class));
        });
  }

  @Bean
  Operation personalMcpEdit() {
    return command(
        "mcp.edit",
        i -> {
          i.data().putNull("secretPatch");
          var update = i.update(McpServerUpdateDTO.class);
          // A replacement command or URL would receive the retained private environment/headers.
          var current = mcp.get(i.owner(), i.id());
          if (current.version() != i.version()) {
            throw DomainException.versionConflict("mcpServer", i.version(), current.version());
          }
          if (!current.secretConfigured().isEmpty()) {
            return confirmation(i);
          }
          return mcp.update(i.owner(), i.id(), update);
        });
  }

  @Bean
  Operation personalMcpDelete() {
    return command("mcp.delete", approvals::execute);
  }

  @Bean
  Operation personalPackageList() {
    return command("skill-package.list", i -> packages.list(i.owner()));
  }

  @Bean
  Operation personalPackageShow() {
    return command("skill-package.show", i -> packages.get(i.owner(), i.id()));
  }

  @Bean
  Operation personalPackageCreate() {
    return command("skill-package.create", i -> savePackage(i, false));
  }

  @Bean
  Operation personalPackageEdit() {
    return command("skill-package.edit", i -> savePackage(i, true));
  }

  private Object savePackage(Input i, boolean edit) {
    // StrictJson requires every record component, including nullable server-owned fields.
    var data = i.data();
    data.putNull("accessToken");
    data.putNull("env");
    for (var field : List.of("repository", "branch", "includePatterns", "description")) {
      if (!data.has(field)) {
        data.putNull(field);
      }
    }
    if (edit) {
      data.put("packageId", i.id().longValue());
      data.put("expectedVersion", i.version());
    } else {
      data.putNull("packageId");
      data.putNull("expectedVersion");
    }
    return packages.save(i.owner(), i.body(SkillPackageSaveRequestDTO.class));
  }

  @Bean
  Operation personalPackageUpdate() {
    return command(
        "skill-package.update",
        i -> {
          var current = packages.get(i.owner(), i.id());
          if (current.version() != i.version()) {
            throw DomainException.versionConflict("skill_package", i.version(), current.version());
          }
          var preview =
              packages.preview(
                  i.owner(), new SkillPackagePreviewRequestDTO(i.id(), null, null, null, null));
          return packages.save(
              i.owner(),
              new SkillPackageSaveRequestDTO(
                  i.id(),
                  null,
                  null,
                  null,
                  null,
                  current.name(),
                  current.description(),
                  preview.commitId(),
                  i.version(),
                  null));
        });
  }

  @Bean
  Operation personalPackageDelete() {
    return command("skill-package.delete", approvals::execute);
  }

  private ProviderDTO provider(Input input) {
    return catalog.provider(input.owner(), input.id());
  }

  @Bean
  Operation personalProviderList() {
    return command("provider.list", i -> providers.listProviders(i.owner()));
  }

  @Bean
  Operation personalProviderShow() {
    return command("provider.show", this::provider);
  }

  @Bean
  Operation personalProviderModels() {
    return command(
        "provider.models", i -> providers.listRemoteModelIds(i.owner(), provider(i).getName()));
  }

  @Bean
  Operation personalProviderCreate() {
    return command(
        "provider.create",
        i -> providers.createProvider(i.owner(), i.body(ProviderCreateDTO.class)));
  }

  @Bean
  Operation personalProviderEdit() {
    return command(
        "provider.edit",
        i ->
            catalog.editProvider(
                i.owner(), i.id(), i.update(ProviderUpdateDTO.class), i.data().has("baseUrl")));
  }

  @Bean
  Operation personalProviderDelete() {
    return command("provider.delete", approvals::execute);
  }

  @Bean
  Operation personalModelList() {
    return command("model.list", i -> list(i, false));
  }

  @Bean
  Operation personalModelShow() {
    return command("model.show", i -> model(i, false));
  }

  @Bean
  Operation personalModelCreate() {
    return command("model.create", i -> createModel(i, false));
  }

  @Bean
  Operation personalModelEdit() {
    return command("model.edit", i -> editModel(i, false));
  }

  @Bean
  Operation personalModelDelete() {
    return command("model.delete", approvals::execute);
  }

  @Bean
  Operation personalModelGroupList() {
    return command("model-group.list", i -> list(i, true));
  }

  @Bean
  Operation personalModelGroupShow() {
    return command("model-group.show", i -> model(i, true));
  }

  @Bean
  Operation personalModelGroupCreate() {
    return command("model-group.create", i -> createModel(i, true));
  }

  @Bean
  Operation personalModelGroupEdit() {
    return command("model-group.edit", i -> editModel(i, true));
  }

  @Bean
  Operation personalModelGroupDelete() {
    return command("model-group.delete", approvals::execute);
  }

  private List<ModelDTO> list(Input input, boolean group) {
    return catalog.list(input.owner(), group);
  }

  private ModelDTO model(Input input, boolean group) {
    return catalog.model(input.owner(), input.id(), group);
  }

  private ModelDTO createModel(Input input, boolean group) {
    input.modelType(group ? "GROUP" : "MODEL");
    return models.createModel(input.owner(), input.body(ModelCreateDTO.class));
  }

  private ModelDTO editModel(Input input, boolean group) {
    input.modelType(group ? "GROUP" : "MODEL");
    var update = input.update(ModelUpdateDTO.class);
    return catalog.editModel(input.owner(), input.id(), group, update);
  }

  @Bean
  Operation personalPluginList() {
    return command("plugin.list", i -> plugins.listPlugins(i.owner()));
  }

  @Bean
  Operation personalPluginShow() {
    return command("plugin.show", i -> plugins.getPlugin(i.owner(), i.subject()));
  }

  @Bean
  Operation personalPluginEdit() {
    return command(
        "plugin.edit",
        i -> {
          var values = i.data().get("values");
          require(i.data().size() == 1 && values != null && values.isObject());
          return plugins.updateConfiguration(
              i.owner(), i.subject(), i.version(), JsonValues.write(values), Map.of(), false);
        });
  }

  @Bean
  Operation personalPluginEnable() {
    return command("plugin.enable", i -> toggle(i, true));
  }

  @Bean
  Operation personalPluginDisable() {
    return command("plugin.disable", i -> toggle(i, false));
  }

  private Object toggle(Input i, boolean enabled) {
    var config = plugins.getPlugin(i.owner(), i.subject()).getConfiguration();
    var type = config.getValuesSchema().at("/properties/enabled/type");
    require(type.isString() && "boolean".equals(type.stringValue()));
    if (config.getVersion() != i.version()) {
      throw DomainException.versionConflict("plugin", i.version(), config.getVersion());
    }
    var values = (ObjectNode) JsonValues.readTree(config.getValuesJson());
    values.put("enabled", enabled);
    if (!i.authorized().getAsBoolean()) {
      throw DomainException.forbidden("ACCESS_REVOKED", "Execution no longer authorized");
    }
    return plugins.updateConfiguration(
        i.owner(), i.subject(), i.version(), JsonValues.write(values), Map.of(), false);
  }

  private static Map<String, String> confirmation(Input input) {
    return Map.of(
        "code",
        "USER_CONFIRMATION_REQUIRED",
        "outcome",
        "NOT_STARTED",
        "message",
        "Real user confirmation is required outside the CLI.");
  }
}
