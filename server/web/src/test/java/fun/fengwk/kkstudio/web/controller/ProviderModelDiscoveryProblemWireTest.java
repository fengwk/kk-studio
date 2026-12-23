package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.http.ProviderController;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderConfigurationCodec;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

class ProviderModelDiscoveryProblemWireTest {

  /** 真实探测与异常映射保留上游状态，但不会将错误正文写入 problem JSON。 */
  @Test
  void reportsUpstreamStatusWithoutErrorBody() throws Exception {
    String marker = "synthetic-upstream-error-body-marker";
    byte[] body = marker.getBytes(StandardCharsets.UTF_8);
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext(
        "/v1/models",
        exchange -> {
          try (exchange) {
            exchange.sendResponseHeaders(401, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    upstream.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      UUID ownerUserId = UUID.randomUUID();
      StudioPrincipal principal =
          new StudioPrincipal(ownerUserId, "provider-owner", StudioRole.USER);
      ProviderRepository repository = mock(ProviderRepository.class);
      when(repository.getByName(ownerUserId, "fixture"))
          .thenReturn(
              Provider.builder()
                  .ownerUserId(ownerUserId)
                  .name("fixture")
                  .providerType(ProviderType.OPENAI)
                  .baseUrl("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1")
                  .build());
      JsonMapper mapper = JsonMapper.builder().build();
      ProviderService service =
          new ProviderService(
              repository,
              new ProviderConfigurationCodec(mapper),
              new AgentEditableSupport(),
              new ProviderModelDiscovery(client, Duration.ofSeconds(5)),
              mock(ModelRepository.class),
              new ModelRuntimeConfigParser(mapper));
      MockMvc mvc =
          MockMvcBuilders.standaloneSetup(new ProviderController(service))
              .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
              .setControllerAdvice(new ProblemAdvice(new MessageService()))
              .build();

      mvc.perform(
              get("/api/platform/providers/fixture/remote-models")
                  .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
          .andExpect(status().isBadGateway())
          .andExpect(jsonPath("$.code").value("upstream_failed"))
          .andExpect(jsonPath("$.detail").value("Provider model list returned HTTP 401"))
          .andExpect(content().string(not(containsString(marker))));
    } finally {
      upstream.stop(0);
    }
  }
}
