package fun.fengwk.kkstudio.platform.orchestration.personal;

import static fun.fengwk.kkstudio.platform.orchestration.personal.PersonalCommand.require;

import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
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
import java.util.Objects;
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
  private final TransactionTemplate snapshot;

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
      PlatformTransactionManager transactions) {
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
    // Resolve numeric IDs and perform name-based CAS against the same catalog snapshot.
    snapshot = new TransactionTemplate(transactions);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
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
    return command("agent.delete", PersonalOperations::confirmation);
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
    return command("environment.delete", PersonalOperations::confirmation);
  }

  @Bean
  Operation personalEnvironmentShare() {
    return command("environment.share", PersonalOperations::confirmation);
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
          return skills.sync(host, List.of(), true);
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
    return command("mcp.delete", PersonalOperations::confirmation);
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
    return command("skill-package.delete", PersonalOperations::confirmation);
  }

  private ProviderDTO provider(Input input) {
    return owned(providers.listProviders(input.owner()), ProviderDTO::getId, input.id());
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
        i -> {
          var update = i.update(ProviderUpdateDTO.class);
          return snapshot.execute(
              status -> {
                var current = provider(i);
                // Never redirect a retained credential to a CLI-supplied endpoint.
                if (!i.data().has("baseUrl")) {
                  update.setBaseUrl(current.getBaseUrl());
                }
                require(
                    !current.getCredential().configured()
                        || Objects.equals(current.getBaseUrl(), update.getBaseUrl()));
                return providers.updateProvider(i.owner(), current.getName(), update);
              });
        });
  }

  @Bean
  Operation personalProviderDelete() {
    return command("provider.delete", PersonalOperations::confirmation);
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
    return command("model.delete", PersonalOperations::confirmation);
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
    return command("model-group.delete", PersonalOperations::confirmation);
  }

  private List<ModelDTO> list(Input input, boolean group) {
    return models.listModels(input.owner()).stream()
        .filter(m -> (m instanceof ModelGroupDTO) == group)
        .toList();
  }

  private ModelDTO model(Input input, boolean group) {
    return owned(list(input, group), ModelDTO::getId, input.id());
  }

  private ModelDTO createModel(Input input, boolean group) {
    input.modelType(group ? "GROUP" : "MODEL");
    return models.createModel(input.owner(), input.body(ModelCreateDTO.class));
  }

  private ModelDTO editModel(Input input, boolean group) {
    input.modelType(group ? "GROUP" : "MODEL");
    var update = input.update(ModelUpdateDTO.class);
    return snapshot.execute(
        status -> models.updateModel(input.owner(), model(input, group).getName(), update));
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

  private static <T> T owned(List<T> rows, Function<T, Long> key, Long id) {
    return rows.stream()
        .filter(row -> id.equals(key.apply(row)))
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("resource"));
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
