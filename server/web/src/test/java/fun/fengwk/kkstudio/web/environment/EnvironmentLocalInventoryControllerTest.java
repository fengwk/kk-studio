package fun.fengwk.kkstudio.web.environment;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryItem;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.Optional;
import java.util.UUID;

class EnvironmentLocalInventoryControllerTest {

  private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(UUID.randomUUID(), "studio-user", StudioRole.USER);
  private EnvironmentAccessQuery access;
  private EnvironmentHostQueries hostQueries;
  private HostStamp stamp;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    access = mock(EnvironmentAccessQuery.class);
    hostQueries = mock(EnvironmentHostQueries.class);
    stamp = new HostStamp(EnvironmentId.of(ENV_ID), UUID.randomUUID());
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), false, true)));
    when(hostQueries.ready(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(stamp));
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new EnvironmentLocalInventoryController(access, hostQueries))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                post("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  @Test
  void returnsOwnerInventoryWithOptionalDescriptionsAndNoConfigs() throws Exception {
    when(hostQueries.inventory(stamp, "claude", "/workspace", "skills"))
        .thenReturn(
            LocalInventoryResult.newBuilder()
                .setKind(LocalInventoryResult.Kind.OK)
                .setPartial(true)
                .addItems(
                    LocalInventoryItem.newBuilder().setName("review").setDescription("Review code"))
                .addItems(LocalInventoryItem.newBuilder().setName("plain"))
                .build());

    mockMvc
        .perform(request("claude", "{\"cwd\":\"/workspace\",\"kind\":\"skills\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ok"))
        .andExpect(jsonPath("$.partial").value(true))
        .andExpect(jsonPath("$.items[0].name").value("review"))
        .andExpect(jsonPath("$.items[0].description").value("Review code"))
        .andExpect(jsonPath("$.items[1].name").value("plain"))
        .andExpect(jsonPath("$.items[1].description").doesNotExist());

    verify(hostQueries).inventory(stamp, "claude", "/workspace", "skills");
  }

  @Test
  void mapsUnsupportedAndUnavailableStatuses() throws Exception {
    for (LocalInventoryResult.Kind kind :
        new LocalInventoryResult.Kind[] {
          LocalInventoryResult.Kind.UNSUPPORTED, LocalInventoryResult.Kind.UNAVAILABLE
        }) {
      when(hostQueries.inventory(stamp, "codex", "/workspace", "tools"))
          .thenReturn(LocalInventoryResult.newBuilder().setKind(kind).build());
      mockMvc
          .perform(request("codex", "{\"cwd\":\"/workspace\",\"kind\":\"tools\"}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value(kind.name().toLowerCase()))
          .andExpect(jsonPath("$.partial").value(false))
          .andExpect(jsonPath("$.items").isArray())
          .andExpect(jsonPath("$.items.length()").value(0));
    }
  }

  @Test
  void rejectsNonOwnerWithoutQueryingHost() throws Exception {
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(UUID.randomUUID(), false, true)));
    mockMvc
        .perform(request("claude", "{\"cwd\":\"/workspace\",\"kind\":\"skills\"}"))
        .andExpect(status().isNotFound());
    verifyNoInteractions(hostQueries);
  }

  @Test
  void rejectsInvalidRuntimeCwdKindAndUnknownFieldsWithoutQueryingHost() throws Exception {
    for (String body :
        new String[] {
          "{\"cwd\":\"relative\",\"kind\":\"skills\"}",
          "{\"cwd\":\"/workspace\",\"kind\":\"configs\"}",
          "{\"cwd\":\"/workspace\",\"kind\":\"skills\",\"config\":{}}",
          "{\"cwd\":\" /workspace\",\"kind\":\"skills\"}",
          "{\"cwd\":\"/workspace\"}"
        }) {
      mockMvc.perform(request("claude", body)).andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(request("a".repeat(129), "{\"cwd\":\"/workspace\",\"kind\":\"skills\"}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(hostQueries);
  }

  @Test
  void reportsUnavailableWhenEnvironmentIsNotReady() throws Exception {
    when(hostQueries.ready(EnvironmentId.of(ENV_ID))).thenReturn(Optional.empty());
    mockMvc
        .perform(request("claude", "{\"cwd\":\"/workspace\",\"kind\":\"skills\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("HOST_PREPARATION_UNAVAILABLE"));
  }

  private static MockHttpServletRequestBuilder request(String runtime, String body) {
    return post(
            "/api/platform/environments/{environmentId}/local-runtimes/{runtime}/inventory",
            ENV_ID,
            runtime)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body);
  }
}
