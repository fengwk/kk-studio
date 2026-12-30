package fun.fengwk.kkstudio.platform.orchestration.personal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewDTO;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

class PersonalOperationsTest {
  private final PersonalApprovalService approvals = mock();
  private final McpServerService mcp = mock();
  private final SkillPackageService packages = mock();
  private final EnvironmentHostQueries hosts = mock();
  private final EnvironmentSkillSync sync = mock();
  private final PlatformTransactionManager transactions = mock();
  private final AgentShareService agentShares = mock();
  private final EnvironmentShareService environmentShares = mock();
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
    factory.registerSingleton("approvals", approvals);
    factory.registerSingleton("agents", agents);
    factory.registerSingleton("agentShares", agentShares);
    factory.registerSingleton("environmentShares", environmentShares);
    factory.registerSingleton("mcp", mcp);
    factory.registerSingleton("packages", packages);
    factory.registerSingleton("hosts", hosts);
    factory.registerSingleton("sync", sync);
    factory.registerSingleton("providers", providers);
    factory.registerSingleton("models", models);
    factory.registerSingleton("environments", environments);
    factory.registerSingleton("plugins", plugins);
    factory.registerSingleton("json", JsonMapper.builder().build());
    factory.registerSingleton("transactions", transactions);
    context.register(PersonalOperations.class, PersonalCatalogService.class);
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
    assertThat(operations).hasSize(48);
    for (String resource :
        List.of(
            "agent", "environment", "provider", "model", "model-group", "skill-package", "mcp")) {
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

  @Test
  void togglesOnlyDeclaredBooleanAndPreservesOtherDesiredValues() {
    var plugin = new PluginDTO();
    var config = new PluginConfigurationDTO();
    plugin.setConfiguration(config);
    config.setVersion(3L);
    config.setValuesJson("{\"enabled\":false,\"timeout\":123}");
    when(plugins.getPlugin(42L, "demo")).thenReturn(plugin);
    config.setValuesSchema(JsonValues.readTree("{\"properties\":{}}"));
    invalid("plugin.enable", "demo", "--expect-version", "3");
    config.setValuesSchema(
        JsonValues.readTree("{\"properties\":{\"enabled\":{\"type\":\"string\"}}}"));
    invalid("plugin.disable", "demo", "--expect-version", "3");
    config.setValuesSchema(
        JsonValues.readTree("{\"properties\":{\"enabled\":{\"type\":\"boolean\"}}}"));
    assertThat(call("plugin.enable", "demo", "--expect-version", "4").getResultJson())
        .contains("VERSION_CONFLICT");
    call("plugin.enable", "demo", "--expect-version", "3");
    verify(plugins)
        .updateConfiguration(
            42L, "demo", 3L, "{\"enabled\":true,\"timeout\":123}", Map.of(), false);
    config.setValuesJson("{\"enabled\":true,\"timeout\":123}");
    call("plugin.disable", "demo", "--expect-version", "3");
    verify(plugins)
        .updateConfiguration(
            42L, "demo", 3L, "{\"enabled\":false,\"timeout\":123}", Map.of(), false);
  }

  @Test
  void routesEveryDeleteAndEnvironmentShareThroughApproval() {
    for (var resource :
        List.of(
            "agent", "environment", "model", "model-group", "provider", "mcp", "skill-package")) {
      call(resource + ".delete", "7", "--expect-version", "1");
      verify(approvals)
          .execute(
              argThat(
                  i ->
                      i.operation().equals("user." + resource + ".delete")
                          && i.id() == 7L
                          && i.version() == 1
                          && i.confirmation() == null));
    }
    call("environment.share", "7", "--user", "5");
    verify(approvals)
        .execute(argThat(i -> i.operation().equals("user.environment.share") && i.user() == 5L));
    verifyNoInteractions(agents, environments, environmentShares, providers, models, mcp, packages);
  }

  @Test
  void sensitiveActionsCannotBeApprovedByCli() {
    var token = new UUID(1, 2).toString();
    confirmation("agent.delete", "8", "--expect-version", "1", "--confirmation", token);
    invalid("agent.share", "7", "--user", "5", "--confirmation", token);
    invalid("environment.share", "7", "--user", "5", "--confirmation", "bad");
    invalid("agent.delete", "7", "--expect-version", "1", "--confirmation", "1-1-1-1-1");
    verifyNoInteractions(environmentShares);
    invalid("environment.share", "7", "--user", "05");
    confirmation(
        "agent.edit", "8", "--data", "{\"cliPermissions\":[\"SHARE\"]}", "--expect-version", "1");
    confirmation("agent.edit", "8", "--data", "{\"tools\":[\"shell\"]}", "--expect-version", "1");
    invalid("environment.create", "--data", "{\"variables\":{}}");
    invalid("skill-package.create", "--data", "{\"env\":{}}");
    invalid("skill-package.create", "--data", "{\"packageId\":3}");
    invalid("mcp.create", "--data", "{\"secretPatch\":{}}");
    verifyNoInteractions(agents, environments, providers, models, mcp, packages);
  }

  @Test
  void sharesOnlyWithExplicitRecipientAsActingOwner() {
    invalid("agent.share", "3", "--owner", "5");
    invalid("environment.unshare", "3", "--user", "0");
    call("agent.share", "3", "--user", "5");
    call("agent.unshare", "3", "--user", "5");
    call("environment.unshare", "7", "--user", "5");
    verify(agentShares).share(42L, 3L, 5L);
    verify(agentShares).unshare(42L, 3L, 5L);
    verify(environmentShares).unshare(42L, 7L, 5L);
    verifyNoMoreInteractions(agentShares, environmentShares);
  }

  private void confirmation(String name, String... args) {
    assertThat(call(name, args).getResultJson())
        .contains("USER_CONFIRMATION_REQUIRED", "NOT_STARTED");
  }

  @Test
  void mcpEditsCannotReuseSecretsAtAnotherEndpoint() {
    when(mcp.get(42L, 3L))
        .thenReturn(new McpServerDTO("3", "example", null, Map.of("headers.test", true), 1L));
    var data =
        "{\"name\":\"example\",\"config\":{\"type\":\"http\",\"url\":\"https://example.org\"}}";
    call("mcp.create", "--data", data);
    verify(mcp).create(eq(42L), argThat(dto -> dto.secretPatch() == null));
    confirmation("mcp.edit", "3", "--data", data, "--expect-version", "1");
    verify(mcp).get(42L, 3L);
    verifyNoMoreInteractions(mcp);
  }

  @Test
  void packageWritesBindOnlyCommandIdsAndVersions() {
    var data =
        "{\"name\":\"demo\",\"repository\":\"https://example.org/test.git\",\"commitId\":\""
            + "a".repeat(40)
            + "\"}";
    call("skill-package.create", "--data", data);
    verify(packages)
        .save(
            eq(42L),
            argThat(
                dto ->
                    dto.packageId() == null
                        && dto.expectedVersion() == null
                        && dto.accessToken() == null));
    call("skill-package.edit", "3", "--data", data, "--expect-version", "2");
    verify(packages)
        .save(
            eq(42L),
            argThat(
                dto -> Long.valueOf(3L).equals(dto.packageId()) && dto.expectedVersion() == 2L));
  }

  @Test
  void refreshPinsPreviewAndKeepsOwnedPackageSettings() {
    var current = mock(SkillPackageDTO.class);
    when(current.version()).thenReturn(2L);
    when(current.name()).thenReturn("demo");
    when(packages.get(42L, 3L)).thenReturn(current);
    var preview = mock(SkillPackagePreviewDTO.class);
    when(preview.commitId()).thenReturn("a".repeat(40));
    when(packages.preview(eq(42L), argThat(dto -> dto.packageId() == 3L))).thenReturn(preview);
    call("skill-package.update", "3", "--expect-version", "2");
    verify(packages)
        .save(
            eq(42L),
            argThat(
                dto ->
                    dto.packageId() == 3L
                        && dto.name().equals("demo")
                        && dto.expectedVersion() == 2L
                        && dto.commitId().equals("a".repeat(40))
                        && dto.env() == null));
  }

  @Test
  void environmentCommandsRequireOwnershipBeforeHostAccess() {
    call("environment.logs", "3");
    verify(environments).listEvents(42L, EnvironmentId.of(3L));
    when(environments.get(42L, EnvironmentId.of(3L)))
        .thenThrow(DomainException.notFound("environment"));
    assertThat(call("environment.sync", "3").getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verifyNoInteractions(hosts, sync);
    var stamp = new EnvironmentHostQueries.HostStamp(EnvironmentId.of(4L), new UUID(1, 2));
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.of(stamp));
    call("environment.sync", "4");
    verify(environments).get(42L, stamp.environmentId());
    verify(sync).sync(stamp);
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
        .updateModel(eq(42L), eq("ensemble"), argThat(dto -> dto.getExpectedVersion() == 2L));
    assertThat(
            call("model-group.edit", "5", "--data", "{\"group\":{}}", "--expect-version", "2")
                .getResultJson())
        .contains("VERSION_CONFLICT");
  }

  @Test
  void providerLookupAndCasRunInOneRepeatableReadSnapshot() {
    var status = new SimpleTransactionStatus();
    when(transactions.getTransaction(any())).thenReturn(status);
    var provider = new ProviderDTO();
    provider.setId(7L);
    provider.setName("demo");
    provider.setCredential(SecretConfiguredDTO.of(false));
    when(providers.listProviders(42L)).thenReturn(List.of(provider));
    call("provider.edit", "7", "--data", "{\"description\":\"updated\"}", "--expect-version", "2");
    var order = inOrder(transactions, providers);
    order
        .verify(transactions)
        .getTransaction(
            argThat(
                tx -> tx.getIsolationLevel() == TransactionDefinition.ISOLATION_REPEATABLE_READ));
    order.verify(providers).listProviders(42L);
    order
        .verify(providers)
        .updateProvider(eq(42L), eq("demo"), argThat(dto -> dto.getExpectedVersion() == 2L));
    order.verify(transactions).commit(status);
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
    var agent = new AgentDTO();
    agent.setId(5L);
    agent.setVersion(12L);
    agent.setCliPermissions(List.of());
    when(agents.listAgents(42L)).thenReturn(List.of(agent));
    call("agent.edit", "5", "--data", "{\"driver\":\"BUILTIN\"}", "--expect-version", "12");
    verify(agents)
        .updateAgent(
            eq(42L),
            eq(5L),
            argThat(dto -> dto.getExpectedVersion() == 12L && dto.getCliPermissions().isEmpty()));
  }
}
