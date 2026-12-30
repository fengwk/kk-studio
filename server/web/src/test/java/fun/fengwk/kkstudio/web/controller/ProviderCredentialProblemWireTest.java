package fun.fengwk.kkstudio.web.controller;

import static fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport.httpMessageConverter;
import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.http.ProviderController;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.WebTestIds;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

class ProviderCredentialProblemWireTest {

  private static final String PROVIDERS = "/api/platform/providers";
  private static final String UPDATE_FIELDS =
      "\"expectedVersion\":\"0\",\"modelCallTimeoutMillis\":\"1800000\","
          + "\"modelCallIdleTimeoutMillis\":\"120000\"";

  private final Long owner = nextId();
  private final ProviderRepository repository = mock(ProviderRepository.class);
  private final Provider current =
      Provider.builder()
          .id(nextId())
          .ownerUserId(owner)
          .name("fixture")
          .providerType(ProviderType.OPENAI)
          .credential("synthetic-stored-value")
          .version(0L)
          .build();
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    when(repository.getByNameForUpdate(owner, current.name())).thenReturn(current);
    var service =
        new ProviderService(
            repository,
            new AgentEditableSupport(),
            mock(ProviderModelDiscovery.class),
            mock(ModelRepository.class),
            mock(ModelRuntimeConfigParser.class),
            WebTestIds::nextId);
    mvc =
        MockMvcBuilders.standaloneSetup(new ProviderController(service))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .setMessageConverters(httpMessageConverter())
            .defaultRequest(
                post("/")
                    .contentType(MediaType.APPLICATION_JSON)
                    .requestAttr(
                        StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                        new StudioPrincipal(owner, StudioRole.USER)))
            .build();
  }

  @Test
  void oversizedCredentialReturnsSameSafeFieldErrorOnCreateAndUpdate() throws Exception {
    String marker = "synthetic-credential-marker";
    String oversized = marker + "v".repeat(513 - marker.length());
    String credential = "\"credential\":{\"operation\":\"SET\",\"value\":\"" + oversized + "\"}";

    assertCredentialLimit(
        mvc.perform(
            post(PROVIDERS)
                .content(
                    "{\"name\":\"new-fixture\",\"providerType\":\"openai\"," + credential + "}")),
        marker);
    assertCredentialLimit(
        mvc.perform(
            put(PROVIDERS + "/fixture").content("{" + UPDATE_FIELDS + "," + credential + "}")),
        marker);
    verify(repository, never()).create(any());
    verify(repository, never()).updateById(any(), anyLong());
  }

  @Test
  void omittedCredentialKeepsStoredValue() throws Exception {
    when(repository.updateById(any(), eq(0L))).thenReturn(true);
    when(repository.getById(owner, current.id()))
        .thenReturn(current.toBuilder().version(1L).build());

    mvc.perform(put(PROVIDERS + "/fixture").content("{" + UPDATE_FIELDS + "}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.credential.configured").value(true))
        .andExpect(content().string(not(containsString(current.credential()))));
    verify(repository)
        .updateById(argThat(updated -> current.credential().equals(updated.credential())), eq(0L));
  }

  private static void assertCredentialLimit(ResultActions response, String marker)
      throws Exception {
    response
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("credential must not exceed 512 characters"))
        .andExpect(jsonPath("$.errors.credential").value("must not exceed 512 characters"))
        .andExpect(content().string(not(containsString(marker))));
  }
}
