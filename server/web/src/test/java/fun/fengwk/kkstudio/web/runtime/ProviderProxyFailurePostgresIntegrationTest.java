package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@ResourceLock("jvm-proxy-selector")
@Import(ProviderProxyFailurePostgresIntegrationTest.HookConfiguration.class)
class ProviderProxyFailurePostgresIntegrationTest extends WebPostgresTestSupport {
  @MockitoBean SkillRelay skillRelay;
  private static final String REMEDIATION =
      "Add the destination host to backendNetwork.noProxyHosts and retry.";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper json;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private HarnessWorkDispatcher workers;
  @Autowired private SystemSettingsSnapshot settings;
  @Autowired private EnvironmentDaemonServer daemon;
  @Autowired private HostPreparationHooks hooks;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID nodeInstanceId;

  @Test
  void exposesProxyConflictInFailedTurnHistoryAndModelDiscovery() throws Exception {
    Long actor = WebAccountTestFixture.adminUserId(jdbc);
    Long space = chatSpaces.create(actor, "Provider proxy test").id();
    Long environment = nextId();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config) values (?,?,'Fixture','{}'::jsonb)",
        environment,
        actor);
    Long agent =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
            actor);
    UUID daemonInstance = UUID.randomUUID();
    jdbc.update(
        """
        insert into environment_connection(environment_id,cluster_node_id,lease_token,
          daemon_instance_id,route_generation,daemon_public_key,status,ready_metadata,last_seen_at,
          lease_until)
        values (?, ?, gen_random_uuid(), ?, gen_random_uuid(), decode(repeat('01',32),'hex'),
          'READY', '{"daemonVersion":"fixture-daemon","hostInfo":{"operatingSystem":"linux",
          "timeZone":"UTC","userName":"fixture","homeDirectory":"/srv/fixture-home",
          "tempDirectory":"/tmp","architecture":"amd64"}}'::jsonb, statement_timestamp(),
          statement_timestamp() + interval '1 hour')
        """,
        environment,
        nodeInstanceId,
        daemonInstance);
    assertSame(hooks.daemon, daemon);
    hooks.readyDaemon.set(new ReadyDaemon(EnvironmentId.of(environment), daemonInstance));

    var requests = new AtomicInteger();
    var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext(
        "/",
        exchange -> {
          try (exchange) {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
          }
        });
    upstream.start();
    var previous = settings.get();
    String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort();
    try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
      jdbc.update(
          "update provider set base_url = ? where owner_user_id = ? and name = 'stub'",
          endpoint + "/v1",
          actor);
      SystemSettingsTestFixture.replace(settings, withProxy(previous, endpoint));
      workers.start();
      String body =
          json.writeValueAsString(
              Map.of(
                  "title",
                  "Model request",
                  "environmentId",
                  environment,
                  "cwd",
                  "/work",
                  "workspaceMode",
                  "EXISTING",
                  "agentId",
                  agent,
                  "contents",
                  List.of(Map.of("type", "TEXT", "text", "Test the provider"))));
      var created =
          send(
              client,
              request("/api/chat-spaces/" + space + "/sessions")
                  .header("Content-Type", "application/json")
                  .header("Idempotency-Key", UUID.randomUUID().toString())
                  .POST(HttpRequest.BodyPublishers.ofString(body)),
              200);
      Long session = Long.valueOf(created.required("sessionId").asString());
      String thread = created.required("threadId").asString();
      var items = awaitTerminalHistory(client, thread);
      var end = entry(items, "TURN_END");
      assertNotNull(end, () -> items.toString());
      assertEquals("FAILED", end.required("payload").required("outcome").asString());
      var failure = entry(items, "ASSISTANT_ERROR");
      assertNotNull(failure, () -> items.toString());
      String message = failure.required("payload").required("error").required("message").asString();
      String durable =
          jdbc.queryForObject(
              "select payload #>> '{error,message}' from harness_entry where session_id = ? and kind = 'ASSISTANT_ERROR'",
              String.class,
              session);
      assertTrue(
          message.contains(REMEDIATION), () -> "History: " + message + "; durable: " + durable);
      assertTrue(durable.contains(REMEDIATION));

      var discovery =
          send(client, request("/api/platform/providers/stub/remote-models").GET(), 502);
      assertTrue(
          discovery.required("detail").asString().contains(REMEDIATION),
          () -> discovery.toString());
      assertEquals(0, requests.get(), "neither the proxy nor the Provider may be contacted");
    } finally {
      workers.stop();
      SystemSettingsTestFixture.replace(settings, previous);
      upstream.stop(0);
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class HookConfiguration {
    @Bean
    static HostPreparationHooks hostPreparationHooks() {
      return new HostPreparationHooks();
    }
  }

  private record ReadyDaemon(EnvironmentId environment, UUID instance) {}

  static final class HostPreparationHooks implements BeanPostProcessor {
    private final AtomicReference<ReadyDaemon> readyDaemon = new AtomicReference<>();
    private EnvironmentDaemonServer daemon;

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof EnvironmentDaemonServer real) {
        daemon =
            mock(
                EnvironmentDaemonServer.class,
                withSettings()
                    .spiedInstance(real)
                    .defaultAnswer(
                        call -> {
                          var fixture = readyDaemon.get();
                          if (fixture == null
                              || !call.getMethod().getName().equals("invokeOnReadyInstance")
                              || !fixture.environment().equals(call.getArgument(0))
                              || !fixture.instance().equals(call.getArgument(1))) {
                            return call.callRealMethod();
                          }
                          return respondToHostPreparation(call.getArgument(2), call.getArgument(3));
                        }));
        return daemon;
      }
      return bean;
    }

    /** Studio still routes host preparation to this owner, validates cwd and freezes the turn. */
    private static EnvironmentCapabilityExecutionHandle respondToHostPreparation(
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      String details;
      if (request.descriptor().id().equals(EnvironmentCapabilityIds.FS_READ)) {
        details = "{\"kind\":\"directory\"}";
      } else {
        assertEquals(EnvironmentCapabilityIds.AGENT_CONTEXT, request.descriptor().id());
        details = "{\"skills\":[],\"rules\":[]}";
      }
      listener.onComplete(
          new EnvironmentCapabilityResult(request.call().id(), List.of(), false, details));
      listener.onExitConfirmed();
      return mock(EnvironmentCapabilityExecutionHandle.class);
    }
  }

  @AfterEach
  void disarmHooks() {
    hooks.readyDaemon.set(null);
  }

  private JsonNode awaitTerminalHistory(HttpClient client, String thread) throws Exception {
    String path = "/api/harness/threads/" + thread;
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    JsonNode items;
    do {
      items = send(client, request(path).GET(), 200).required("entries");
      if (entry(items, "TURN_END") != null) {
        return items;
      }
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("No terminal turn entry: " + items);
  }

  private static JsonNode entry(JsonNode items, String type) {
    return items
        .valueStream()
        .filter(item -> type.equals(item.path("entryType").asString()))
        .findFirst()
        .orElse(null);
  }

  private HttpRequest.Builder request(String path) {
    return adminRequest(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(5));
  }

  private JsonNode send(HttpClient client, HttpRequest.Builder request, int status)
      throws Exception {
    var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), response::body);
    return json.readTree(response.body());
  }

  private static SystemSettings withProxy(SystemSettings previous, String proxy) {
    return new SystemSettings(
        previous.tool(),
        previous.aiRuntime(),
        previous.environment(),
        new SystemSettings.BackendNetwork(proxy, "", "127.0.0.1"),
        previous.storageMedia(),
        previous.mux(),
        previous.advanced());
  }
}
