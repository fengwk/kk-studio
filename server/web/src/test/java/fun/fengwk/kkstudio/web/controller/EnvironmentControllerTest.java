package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.format.support.FormattingConversionService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindResponseDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.http.EnvironmentController;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.HttpBoundaryConfiguration;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Standalone HTTP contract tests for the owner-scoped Environment routes and bind redemption. */
class EnvironmentControllerTest {
  private static final Long OWNER = 9007199254741213L;
  private static final Long ENV_ID = 9007199254741214L;
  private static final UUID DEPLOYMENT_ID = UUID.fromString("1b6cee51-4788-44d0-8ace-0be8f039ed61");
  private static final String SELECTOR = DEPLOYMENT_ID + "." + ENV_ID;
  private EnvironmentService environmentService;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    environmentService = mock(EnvironmentService.class);
    StudioNoiseKeys identity = mock(StudioNoiseKeys.class);
    when(identity.deploymentId()).thenReturn(DEPLOYMENT_ID);
    JsonMapper mapper = StrictHttpJsonMapperTestSupport.get();
    HttpBoundaryConfiguration boundary = new HttpBoundaryConfiguration(mapper);
    FormattingConversionService conversion = new FormattingConversionService();
    boundary.addFormatters(conversion);
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new EnvironmentController(environmentService, mapper, "3.0.0", identity))
            .setConversionService(conversion)
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setMessageConverters(
                new StringHttpMessageConverter(StandardCharsets.UTF_8),
                StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setControllerAdvice(
                new HttpBoundaryConfiguration.CanonicalUuidBinding(),
                new ProblemAdvice(new MessageService()))
            .build();
  }

  @Test
  void listAndDetailsAlwaysUseTheSignedInOwner() throws Exception {
    EnvironmentDTO item = environment("dev");
    when(environmentService.list(OWNER)).thenReturn(List.of(item));
    when(environmentService.get(OWNER, EnvironmentId.of(ENV_ID))).thenReturn(item);
    when(environmentService.listEvents(OWNER, EnvironmentId.of(ENV_ID))).thenReturn(List.of());

    mockMvc
        .perform(
            get("/api/platform/environments")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].name").value("dev"))
        .andExpect(jsonPath("$[0].configurationProblems[0].code").value("INVALID_LSP_COMMAND"));
    mockMvc
        .perform(
            get("/api/platform/environments/" + ENV_ID)
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("dev"))
        .andExpect(jsonPath("$.configurationProblems[0].capability").value("lsp"));

    mockMvc
        .perform(
            get("/api/platform/environments/" + ENV_ID + "/events")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));

    verify(environmentService).list(OWNER);
    verify(environmentService).get(OWNER, EnvironmentId.of(ENV_ID));
    verify(environmentService).listEvents(OWNER, EnvironmentId.of(ENV_ID));
  }

  @Test
  void createUpdateEventsAndDeleteUseOwnerAndExpectedVersion() throws Exception {
    when(environmentService.create(eq(OWNER), any(EnvironmentCreateDTO.class)))
        .thenReturn(environment("new"));
    when(environmentService.update(eq(OWNER), eq(EnvironmentId.of(ENV_ID)), any()))
        .thenReturn(environment("changed"));

    mockMvc
        .perform(
            post("/api/platform/environments")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"new\",\"mcpServerIds\":[\"92\",\"91\"],\"daemonConfig\":{\"bashExecutable\":\"/bin/bash\"}}"))
        .andExpect(status().isCreated())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    mockMvc
        .perform(
            put("/api/platform/environments/" + ENV_ID)
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedVersion\":\"6\",\"relayOnly\":true,\"skillPackageIds\":[],\"mcpServerIds\":[\"91\"],\"daemonConfig\":{\"bashExecutable\":\"/usr/bin/bash\"}}"))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            delete("/api/platform/environments/" + ENV_ID)
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal())
                .param("expectedVersion", "7"))
        .andExpect(status().isNoContent());

    var created = ArgumentCaptor.forClass(EnvironmentCreateDTO.class);
    verify(environmentService).create(eq(OWNER), created.capture());
    assertEquals("new", created.getValue().getName());
    assertEquals(List.of("92", "91"), created.getValue().getMcpServerIds());
    assertEquals("/bin/bash", created.getValue().getDaemonConfig().getBashExecutable());
    var updated = ArgumentCaptor.forClass(EnvironmentUpdateDTO.class);
    verify(environmentService).update(eq(OWNER), eq(EnvironmentId.of(ENV_ID)), updated.capture());
    assertEquals(6L, updated.getValue().getExpectedVersion());
    assertTrue(updated.getValue().isRelayOnly());
    assertEquals(List.of("91"), updated.getValue().getMcpServerIds());
    assertEquals("/usr/bin/bash", updated.getValue().getDaemonConfig().getBashExecutable());
    verify(environmentService).delete(OWNER, EnvironmentId.of(ENV_ID), 7L);
  }

  @Test
  void issuingBindCodeIsOwnerScopedAndNoStore() throws Exception {
    when(environmentService.issueBindCode(OWNER, EnvironmentId.of(ENV_ID), 4L))
        .thenReturn(bindCode());

    mockMvc
        .perform(
            post("/api/platform/environments/" + ENV_ID + "/bind-codes")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"4\"}"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.code").value("one-time"))
        .andExpect(jsonPath("$.expiresAt").value(bindCode().getExpiresAt().toEpochMilli()));
  }

  @Test
  void shellCanDownloadStatelessScriptsWithoutACookie() throws Exception {
    String origin = "https://studio.example.test:8443";
    mockMvc
        .perform(
            get(origin + "/api/platform/environments/" + ENV_ID + "/install-script")
                .param("os", "linux"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(content().string(containsString("/v3.0.0/scripts/daemon/install.sh")))
        .andExpect(content().string(containsString("selector='" + SELECTOR + "'")))
        .andExpect(
            content()
                .string(
                    containsString(
                        "install --env \"$selector\" --version '3.0.0' --studio '" + origin + "'")))
        .andExpect(content().string(not(containsString("kk-cli daemon bind"))))
        .andExpect(content().string(not(containsString("KK_STUDIO_BIND_CODE"))))
        .andExpect(content().string(not(containsString("registrationToken"))));
    mockMvc
        .perform(
            get("/api/platform/environments/" + ENV_ID + "/uninstall-script")
                .param("os", "windows"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(content().string(containsString("$selector = '" + SELECTOR + "'")))
        .andExpect(content().string(containsString("-Command uninstall -Env $selector")));
    for (String pathId : List.of(SELECTOR, "01", "9223372036854775808")) {
      mockMvc
          .perform(
              get("/api/platform/environments/" + pathId + "/install-script").param("os", "linux"))
          .andExpect(status().isBadRequest());
    }
    verifyNoInteractions(environmentService);
  }

  @Test
  void malformedOrWronglyTypedBindBodiesHaveOneCredentialErrorAndNoServiceCall() throws Exception {
    for (String body :
        List.of(
            "{",
            "null",
            "[]",
            "{\"environmentId\":1,\"bindCode\":\"x\"}",
            "{\"environmentId\":\"id\",\"bindCode\":null}",
            "{\"environmentId\":\"id\"}",
            "{\"environmentId\":\"id\",\"bindCode\":\"x\",\"extra\":\"y\"}",
            "{\"environmentId\":\"a\",\"environmentId\":\"b\",\"bindCode\":\"x\"}",
            "{\"environmentId\":\"a\",\"bindCode\":\"x\"} trailing")) {
      mockMvc
          .perform(post("/api/daemon/bind").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isUnauthorized())
          .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
          .andExpect(jsonPath("$.code").value("BIND_CODE_INVALID"));
    }
    verifyNoInteractions(environmentService);
  }

  @Test
  void invalidBindCredentialsAreIndistinguishableAndSuccessfulResponseIsNoStore() throws Exception {
    when(environmentService.redeemBindCode("not-a-uuid", "wrong")).thenReturn(Optional.empty());
    mockMvc
        .perform(
            post("/api/daemon/bind")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentId\":\"not-a-uuid\",\"bindCode\":\"wrong\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.code").value("BIND_CODE_INVALID"));

    EnvironmentBindResponseDTO response = new EnvironmentBindResponseDTO();
    response.setEnvironmentId(ENV_ID.toString());
    response.setDeploymentId(DEPLOYMENT_ID.toString());
    response.setEnvironmentName("dev");
    response.setDaemonToken("fresh-token");
    response.setStudioPublicKey("base64-key");
    when(environmentService.redeemBindCode(ENV_ID.toString(), "valid-code"))
        .thenReturn(Optional.of(response));
    mockMvc
        .perform(
            post("/api/daemon/bind")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentId\":\"" + ENV_ID + "\",\"bindCode\":\"valid-code\"}"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.daemonToken").value("fresh-token"))
        .andExpect(jsonPath("$.deploymentId").value(DEPLOYMENT_ID.toString()))
        .andExpect(jsonPath("$.environmentId").value(ENV_ID.toString()));
  }

  private static StudioPrincipal principal() {
    return new StudioPrincipal(OWNER, StudioRole.USER);
  }

  private static EnvironmentDTO environment(String name) {
    EnvironmentDTO dto = new EnvironmentDTO();
    dto.setId(ENV_ID.toString());
    dto.setName(name);
    dto.setDaemonConfig(new DaemonConfigDTO());
    EnvironmentConfigurationProblemDTO problem = new EnvironmentConfigurationProblemDTO();
    problem.setCapability("lsp");
    problem.setVersion(4L);
    problem.setCode("INVALID_LSP_COMMAND");
    problem.setField("lsp.servers.go.command");
    dto.setConfigurationProblems(List.of(problem));
    return dto;
  }

  private static EnvironmentBindCodeDTO bindCode() {
    EnvironmentBindCodeDTO dto = new EnvironmentBindCodeDTO();
    dto.setCode("one-time");
    dto.setExpiresAt(Instant.parse("2026-12-01T00:05:00Z"));
    return dto;
  }
}
