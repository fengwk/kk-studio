package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginFunctionNamesProjection;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.sql.DataSource;

import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Real MiniMax Mavis credential revocation across its catalog-to-POST call on PostgreSQL. */
class MavisCredentialRevocationPostgresIntegrationTest {

  private static final String MAVIS = "minimax-mavis";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final String CATALOG = "{\"tools\":[{\"endpoint\":\"web_search\"}]}";

  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private PluginAuthAttemptRepository authAttemptRepository;
  private PlatformTransactionManager transactionManager;

  @BeforeEach
  void createIsolatedDatabase() {
    DataSource dataSource = WebPostgresTestSupport.createIsolatedDatabase();
    JdbcClient jdbcClient = JdbcClient.create(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbcClient);
    credentialRepository = new PluginCredentialRepository(jdbcClient);
    authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
    transactionManager = new DataSourceTransactionManager(dataSource);
  }

  /** Disconnect on the catalog response must invalidate the same production scope before POST. */
  @Test
  void disconnectBetweenCatalogAndPostRejectsTheNextCredentialResolution() {
    List<String> methods = new ArrayList<>();
    AtomicReference<PluginManagementService> disconnectOnCatalog = new AtomicReference<>();

    contextRunner(
            request -> {
              Class<?> requestType = request.getClass();
              String method = (String) requestType.getMethod("method").invoke(request);
              methods.add(method);
              boolean catalog = method.equals("GET");
              if (catalog) {
                PluginManagementService management = disconnectOnCatalog.getAndSet(null);
                if (management != null) {
                  management.disconnect(OWNER_USER_ID, MAVIS);
                }
              }
              // Mavis is a runtime-only dependency; substitute just the HTTP boundary.
              return Class.forName(requestType.getPackageName() + ".MavisHttpResponse")
                  .getConstructor(int.class, String.class)
                  .newInstance(200, catalog ? CATALOG : "{\"results\":[]}");
            })
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              PluginConfigurationService configuration = configurationService(registry, context);
              PluginManagementService management =
                  managementService(registry, runtime, configuration);

              String attemptId =
                  management.prepareAuth(OWNER_USER_ID, MAVIS, "CN").getAuthAttemptId();
              management.completeAuth(
                  OWNER_USER_ID,
                  MAVIS,
                  attemptId,
                  "minimax-cn://auth-callback?accessToken=" + accessToken());
              assertTrue(credentialRepository.find(OWNER_USER_ID, MAVIS).isPresent());

              methods.clear();
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID, MAVIS)) {
                PluginTool tool =
                    lease.snapshot().pluginTools(MAVIS).stream()
                        .filter(
                            candidate -> candidate.definition().name().equals("mavis_web_search"))
                        .findFirst()
                        .orElseThrow();
                disconnectOnCatalog.set(management);
                PluginTool.Result result =
                    tool.execute(
                        new PluginTool.Request("revoked-call", "{\"query\":\"test\"}", null));

                assertEquals(
                    List.of("GET"), methods, "revocation must prevent the capability POST");
                assertTrue(result.error());
                assertTrue(
                    ((TextResultContent) result.contents().get(0))
                        .text()
                        .startsWith("MAVIS_CREDENTIAL_NOT_CONNECTED"));
              }

              assertTrue(credentialRepository.find(OWNER_USER_ID, MAVIS).isEmpty());
            });
  }

  private ApplicationContextRunner contextRunner(RuntimeMavisTestSupport.RequestHandler handler) {
    DatabasePluginCredentialStore credentialStore =
        new DatabasePluginCredentialStore(credentialRepository, Clock.systemUTC());
    return RuntimeMavisTestSupport.withMavis(
        new ApplicationContextRunner()
            .withUserConfiguration(
                PluginCatalogConfiguration.class,
                PluginCatalogMavisPostgresIntegrationTest.RegistryConfiguration.class)
            .withBean(
                "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""))
            .withBean(
                PluginContextFactory.class,
                () ->
                    new PluginContextFactory(
                        credentialStore,
                        mock(PluginResourceGateway.class),
                        () -> mock(PluginPromptTasks.class),
                        mock(PluginPromptResources.class)))
            .withBean(PluginConfigurationRepository.class, () -> configurationRepository),
        handler);
  }

  private PluginConfigurationService configurationService(
      PluginRegistry registry, ApplicationContext context) {
    return new PluginConfigurationService(
        registry,
        configurationRepository,
        credentialRepository,
        authAttemptRepository,
        context.getBean(PluginContextFactory.class),
        new PluginAgentDependencies(registry, configurationRepository, mock(AgentRepository.class)),
        transactionManager,
        mock(NotificationBus.class));
  }

  private PluginManagementService managementService(
      PluginRegistry registry,
      PluginCatalogRuntime runtime,
      PluginConfigurationService configuration) {
    return new PluginManagementService(
        registry,
        () -> runtime,
        configurationRepository,
        credentialRepository,
        configuration,
        mock(PluginHttpClient.class),
        PluginFunctionNamesProjection.NONE,
        Clock.systemUTC());
  }

  private static String accessToken() {
    long expiration = Instant.now().plusSeconds(86400L * 10).getEpochSecond();
    String payload = "{\"exp\":" + expiration + "}";
    String encoded =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    return "header." + encoded + ".signature";
  }
}
