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
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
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
  private final EnvironmentService environments;
  private final ProviderService providers;
  private final ModelService models;
  private final PluginManagementService plugins;
  private final TransactionTemplate snapshot;

  PersonalOperations(
      ObjectMapper json,
      AgentService agents,
      EnvironmentService environments,
      ProviderService providers,
      ModelService models,
      PluginManagementService plugins,
      PlatformTransactionManager transactions) {
    this.json = json;
    this.agents = agents;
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
        "agent.edit", i -> agents.updateAgent(i.owner(), i.id(), i.update(AgentUpdateDTO.class)));
  }

  @Bean
  Operation personalAgentDelete() {
    return command(
        "agent.delete",
        i -> {
          agents.deleteAgent(i.owner(), i.id(), i.version());
          return deleted(i);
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
    return command(
        "environment.delete",
        i -> {
          environments.delete(i.owner(), EnvironmentId.of(i.id()), i.version());
          return deleted(i);
        });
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
    return command(
        "provider.delete",
        i ->
            snapshot.execute(
                status -> {
                  providers.deleteProvider(i.owner(), provider(i).getName(), i.version());
                  return deleted(i);
                }));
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
    return command("model.delete", i -> deleteModel(i, false));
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
    return command("model-group.delete", i -> deleteModel(i, true));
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

  private Object deleteModel(Input input, boolean group) {
    return snapshot.execute(
        status -> {
          models.deleteModel(input.owner(), model(input, group).getName(), input.version());
          return deleted(input);
        });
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

  private static Map<String, String> deleted(Input input) {
    return Map.of("deleted", input.subject());
  }
}
