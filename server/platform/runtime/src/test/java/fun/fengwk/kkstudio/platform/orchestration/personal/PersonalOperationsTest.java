package fun.fengwk.kkstudio.platform.orchestration.personal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

class PersonalOperationsTest {
  private final AgentService agents = mock();
  private final ProviderService providers = mock();
  private final ModelService models = mock();
  private final EnvironmentService environments = mock();
  private final PluginManagementService plugins = mock();
  private final AnnotationConfigApplicationContext context =
      new AnnotationConfigApplicationContext();
  private Map<String, Operation> operations;

  @BeforeEach
  void register() {
    var factory = context.getBeanFactory();
    factory.registerSingleton("agents", agents);
    factory.registerSingleton("providers", providers);
    factory.registerSingleton("models", models);
    factory.registerSingleton("environments", environments);
    factory.registerSingleton("plugins", plugins);
    factory.registerSingleton("json", JsonMapper.builder().build());
    factory.registerSingleton("transactions", mock(PlatformTransactionManager.class));
    context.register(PersonalOperations.class);
    context.refresh();
    operations =
        context.getBeansOfType(Operation.class).values().stream()
            .collect(Collectors.toMap(Operation::name, Function.identity()));
  }

  @AfterEach
  void close() {
    context.close();
  }

  private ExecutionResult call(String name, String... args) {
    var execution = new Execution(1L, 42L, 3L, 4L, 5L, 6L, 7L, "/tmp", 8L);
    return operations
        .get("user." + name)
        .execute(new ExecutionRequest(execution, 9L, List.of(args), null, null, () -> true));
  }

  @Test
  void registersOnlySupportedCommandsAndRejectsMalformedRequests() {
    assertThat(operations).hasSize(29);
    for (String resource : List.of("agent", "environment", "provider", "model", "model-group")) {
      invalid(resource + ".list", "1");
      invalid(resource + ".show", "01");
      invalid(resource + ".delete", "1");
      invalid(resource + ".edit", "1", "--data", "{}", "--expect-version", "-1");
      invalid(resource + ".create", "--data", "{\"name\":1,\"name\":2}");
    }
    invalid("provider.create", "--data", "{\"credential\":null}");
    invalid("provider.create", "--data", "{\"name\":123}");
    invalid("provider.create", "--data", "{\"name\":\"demo\"} []");
    invalid("agent.create", "--data", "{\"ownerUserId\":1}");
    invalid("plugin.show", " demo");
    invalid("agent.create", "--data", "{\"cliPermissions\":[\"DELETE\"]}");
    invalid("agent.edit", "3", "--data", "{\"expectedVersion\":4}", "--expect-version", "2");
    invalid("environment.create", "--data", "{\"mcpSecretPatch\":{}}");
    invalid("model.create", "--data", "{\"type\":\"GROUP\"}");
    invalid(
        "plugin.edit",
        "demo",
        "--data",
        "{\"confirmCredentialReset\":true}",
        "--expect-version",
        "0");
    invalid(
        "plugin.edit",
        "demo",
        "--data",
        "{\"values\":{\"token\":\"synthetic\"}}",
        "--expect-version",
        "0");
    verifyNoInteractions(agents, providers, models, environments, plugins);
  }

  private void invalid(String name, String... args) {
    assertThat(call(name, args).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  @Test
  void actorScopedCatalogSeparatesModelsAndDelegatesCas() {
    var group = new ModelGroupDTO();
    group.setId(5L);
    group.setName("ensemble");
    when(models.listModels(42L)).thenReturn(List.of(group));
    assertThat(call("model.list").getResultJson()).isEqualTo("[]");
    assertThat(call("model.show", "5").getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    assertThat(call("model-group.show", "5").getResultJson()).contains("ensemble");
    doThrow(DomainException.versionConflict("model", 2, 3))
        .when(models)
        .deleteModel(42L, "ensemble", 2L);
    assertThat(call("model-group.delete", "5", "--expect-version", "2").getResultJson())
        .contains("VERSION_CONFLICT");
  }

  @Test
  void refusesToRedirectRetainedCredentials() {
    var provider = new ProviderDTO();
    provider.setId(7L);
    provider.setCredential(SecretConfiguredDTO.of(true));
    when(providers.listProviders(42L)).thenReturn(List.of(provider));
    invalid(
        "provider.edit",
        "7",
        "--data",
        "{\"baseUrl\":\"https://example.org\"}",
        "--expect-version",
        "2");
    verify(providers).listProviders(42L);
    verifyNoMoreInteractions(providers);
  }

  @Test
  void bindsTypedRequestsAndUsesOnlyActorForEnvironment() {
    call(
        "model-group.create",
        "--data",
        "{\"name\":\"demo\",\"group\":{\"members\":[{\"modelName\":\"one\",\"variant\":\"default\"}]}}");
    verify(models)
        .createModel(
            eq(42L),
            argThat(
                dto ->
                    dto instanceof ModelGroupCreateDTO group
                        && group.getGroup().getMembers().size() == 1));
    call(
        "environment.edit",
        "31",
        "--data",
        "{\"daemonConfig\":{},\"relayOnly\":true}",
        "--expect-version",
        "4");
    verify(environments)
        .update(
            eq(42L),
            eq(EnvironmentId.of(31L)),
            argThat(dto -> dto.isRelayOnly() && dto.getExpectedVersion() == 4L));
  }

  @Test
  void resolvesProviderByOwnedIdAndDoesNotApprovePluginChanges() {
    var provider = new ProviderDTO();
    provider.setId(6L);
    provider.setName("test");
    when(providers.listProviders(42L)).thenReturn(List.of(provider));
    when(providers.listRemoteModelIds(42L, "test")).thenReturn(List.of("remote"));
    assertThat(call("provider.models", "6").getResultJson()).contains("remote");
    call("plugin.edit", "demo", "--data", "{\"values\":{}}", "--expect-version", "0");
    verify(plugins).updateConfiguration(42L, "demo", 0L, "{}", Map.of(), false);
    call("agent.edit", "5", "--data", "{\"driver\":\"BUILTIN\"}", "--expect-version", "12");
    verify(agents).updateAgent(eq(42L), eq(5L), argThat(dto -> dto.getExpectedVersion() == 12L));
  }
}
