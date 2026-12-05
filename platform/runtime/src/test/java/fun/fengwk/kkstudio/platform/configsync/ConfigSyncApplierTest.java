package fun.fengwk.kkstudio.platform.configsync;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;

/** Verify that application writes follow create-only plans under the transaction advisory lock. */
class ConfigSyncApplierTest {

  private final JdbcClient jdbc = mock(JdbcClient.class);
  private final JdbcClient.StatementSpec lock = mock(JdbcClient.StatementSpec.class);
  private final JdbcClient.MappedQuerySpec<Boolean> lockResult =
      mock(JdbcClient.MappedQuerySpec.class);
  private final ProviderService providers = mock(ProviderService.class);
  private final ProviderRepository providerRepository = mock(ProviderRepository.class);
  private final ModelRepository models = mock(ModelRepository.class);
  private final ModelService modelService = mock(ModelService.class);
  private final AgentRepository agents = mock(AgentRepository.class);
  private final AgentService agentService = mock(AgentService.class);
  private final EnvironmentService environments = mock(EnvironmentService.class);
  private final PluginConfigurationService plugins = mock(PluginConfigurationService.class);
  private final PluginAgentDependencies pluginAgentDependencies =
      mock(PluginAgentDependencies.class);

  private final ConfigSyncApplier applier =
      new ConfigSyncApplier(
          jdbc,
          providers,
          providerRepository,
          models,
          modelService,
          agents,
          agentService,
          environments,
          plugins,
          pluginAgentDependencies);

  @BeforeEach
  void configureTransactionLock() {
    when(jdbc.sql(anyString())).thenReturn(lock);
    when(lock.param(any())).thenReturn(lock);
    when(lock.query(Boolean.class)).thenReturn(lockResult);
    when(lockResult.single()).thenReturn(true);
  }

  @Test
  void createsProviderUnderTransactionAdvisoryLock() {
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName("portable-provider");
    properties.setProviderType(ProviderType.OPENAI);
    properties.setBaseUrl("https://api.example.com/v1");
    properties.setCredential(SecretUpdate.set("synthetic-secret"));
    ConfigSyncParser.ProviderSpec provider =
        new ConfigSyncParser.ProviderSpec("portable-provider", properties);
    ConfigSyncPlan plan =
        new ConfigSyncPlan(
            List.of(provider), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

    applier.apply(ConfigSyncFixtures.OWNER_USER_ID, plan);

    verify(jdbc).sql("select true from pg_advisory_xact_lock(?::int, ?::int)");
    verify(providers).createProvider(ConfigSyncFixtures.OWNER_USER_ID, properties);
  }

  @Test
  void emptyPlanPerformsNoCatalogWrites() {
    ConfigSyncPlan plan =
        new ConfigSyncPlan(
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

    applier.apply(ConfigSyncFixtures.OWNER_USER_ID, plan);

    verify(providers, never()).createProvider(any(), any());
    verify(modelService, never()).createModel(any(), any());
    verify(agentService, never()).createAgent(any(), any());
  }
}
