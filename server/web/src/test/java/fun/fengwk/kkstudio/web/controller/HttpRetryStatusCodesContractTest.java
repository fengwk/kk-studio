package fun.fengwk.kkstudio.web.controller;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.http.ProviderController;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSchemaProvider;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;
import fun.fengwk.kkstudio.platform.settings.http.SystemSettingsController;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.List;

/**
 * provider 与 system settings HTTP 边界上的 {@code modelHttpRetryStatusCodes} 契约。
 *
 * <p>用真实 Jackson 3 wire mapper（{@link StrictHttpJsonMapperTestSupport}）与 MockMvc 验证：Provider DTO
 * 始终显式输出 null 覆盖；严格整数数组从 wire 层拒绝 {@code 429.5}/{@code 429.0}/{@code "429"}/null 元素/重复/越界；null
 * 表示继承系统名单。
 */
class HttpRetryStatusCodesContractTest {

  private static final List<String> INVALID_LISTS =
      List.of(
          "[429.5]",
          "[429.0]",
          "[\"429\"]",
          "429.5",
          "429.0",
          "\"429\"",
          "[null]",
          "[429,429]",
          "[399]",
          "[600]",
          "429",
          "{}");

  private ProviderService providerService;
  private SystemSettingsService settingsService;
  private MockMvc mockMvc;
  private StudioPrincipal principal;

  @BeforeEach
  void setUp() {
    providerService = mock(ProviderService.class);
    settingsService = mock(SystemSettingsService.class);
    principal = new StudioPrincipal(nextId(), StudioRole.USER);
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new ProviderController(providerService),
                new SystemSettingsController(
                    settingsService,
                    mock(SystemSettingsSchemaProvider.class),
                    mock(SystemSettingsSnapshot.class)))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                post("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .build();
  }

  /** Provider 公开 DTO 的覆盖字段前端契约为 {@code number[] | null}：无覆盖时也必须显式输出 null。 */
  @Test
  void providerResponseCarriesExplicitNullRetryOverrides() throws Exception {
    ProviderDTO created = new ProviderDTO();
    created.setName("p");
    created.setProviderType(ProviderType.OPENAI);
    created.setVersion(1L);
    when(providerService.createProvider(any(Long.class), any(ProviderCreateDTO.class)))
        .thenReturn(created);

    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"p\",\"providerType\":\"openai\",\"credential\":{\"operation\":\"SET\",\"value\":\"k\"}}"))
        .andExpect(status().is2xxSuccessful())
        .andExpect(jsonPath("$.modelHttpRetryStatusCodes").value(nullValue()));
  }

  /** 合法整数数组与显式 null 都必须被接受：null 表示继承系统名单。 */
  @Test
  void providerCreateAcceptsStrictIntegerListAndExplicitNull() throws Exception {
    when(providerService.createProvider(any(Long.class), any(ProviderCreateDTO.class)))
        .thenReturn(new ProviderDTO());

    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"p\",\"providerType\":\"openai\",\"credential\":{\"operation\":\"SET\",\"value\":\"k\"},"
                        + "\"modelHttpRetryStatusCodes\":[500,503]}"))
        .andExpect(status().is2xxSuccessful());
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"p\",\"providerType\":\"openai\",\"credential\":{\"operation\":\"SET\",\"value\":\"k\"},"
                        + "\"modelHttpRetryStatusCodes\":null}"))
        .andExpect(status().is2xxSuccessful());

    ArgumentCaptor<ProviderCreateDTO> captor = ArgumentCaptor.forClass(ProviderCreateDTO.class);
    verify(providerService, times(2)).createProvider(any(Long.class), captor.capture());
    List<ProviderCreateDTO> values = captor.getAllValues();
    assertEquals(List.of(500, 503), values.get(0).getModelHttpRetryStatusCodes());
    assertNull(values.get(1).getModelHttpRetryStatusCodes());
  }

  /** 严格整数列表在 wire 层一律拒绝非整数/重复/越界，覆盖 system settings 与 Provider create/update。 */
  @Test
  void rejectsNonIntegerRetryStatusListsOverHttp() throws Exception {
    JsonMapper mapper = StrictHttpJsonMapperTestSupport.get();
    ObjectNode create = mapper.createObjectNode().put("name", "p").put("providerType", "openai");
    create.putObject("credential").put("operation", "SET").put("value", "k");
    ObjectNode update =
        mapper
            .createObjectNode()
            .put("expectedVersion", "1")
            .put("modelCallTimeoutMillis", "60000")
            .put("modelCallIdleTimeoutMillis", "30000");
    update.putObject("credential").put("operation", "KEEP");
    var dto =
        new SystemSettingsCodec()
            .toSections(SystemSettingsTestFixture.DEFAULT, new SystemSettingsUpdateDTO());
    dto.setExpectedVersion(1L);
    ObjectNode settings = mapper.valueToTree(dto);
    checkRetryLists(
        post("/api/platform/providers"),
        status().isCreated(),
        create,
        create,
        "modelHttpRetryStatusCodes");
    checkRetryLists(
        put("/api/platform/providers/p"),
        status().isOk(),
        update,
        update,
        "modelHttpRetryStatusCodes");
    checkRetryLists(
        put("/api/platform/settings"),
        status().isOk(),
        settings,
        (ObjectNode) settings.get("aiRuntime"),
        "aiRuntime.modelHttpRetryStatusCodes");
    List<Integer> expected = List.of(500, 503);
    verify(providerService)
        .createProvider(
            eq(principal.userId()),
            argThat(body -> expected.equals(body.getModelHttpRetryStatusCodes())));
    verify(providerService)
        .updateProvider(
            eq(principal.userId()),
            eq("p"),
            argThat(body -> expected.equals(body.getModelHttpRetryStatusCodes())));
    verify(settingsService)
        .update(
            argThat(body -> expected.equals(body.getAiRuntime().getModelHttpRetryStatusCodes())));
    verifyNoMoreInteractions(providerService, settingsService);
  }

  private void checkRetryLists(
      MockHttpServletRequestBuilder request,
      ResultMatcher success,
      ObjectNode body,
      ObjectNode section,
      String path)
      throws Exception {
    request.contentType(MediaType.APPLICATION_JSON);
    section.putArray("modelHttpRetryStatusCodes").add(500).add(503);
    mockMvc.perform(request.content(body.toString())).andExpect(success);
    for (String token : INVALID_LISTS) {
      section.set(
          "modelHttpRetryStatusCodes", StrictHttpJsonMapperTestSupport.get().readTree(token));
      mockMvc
          .perform(request.content(body.toString()))
          .andExpect(status().isBadRequest())
          .andExpect(
              jsonPath("$.detail")
                  .value(
                      path
                          + (token.equals("[null]")
                              ? "[0] is required"
                              : " has an invalid value")));
    }
  }
}
