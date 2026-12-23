package fun.fengwk.kkstudio.web.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentSkillsRoutingService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsRequestDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsResultDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.HttpBoundaryConfiguration;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Owner-only HTTP contract for Environment skills management and local runtime probing. */
class EnvironmentLocalResourcesControllerTest {

  private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(UUID.randomUUID(), "studio-user", StudioRole.USER);
  private static final HostStamp STAMP = new HostStamp(EnvironmentId.of(ENV_ID), UUID.randomUUID());

  private EnvironmentAccessQuery access;
  private EnvironmentHostQueries hosts;
  private EnvironmentSkillsRoutingService skills;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    access = mock(EnvironmentAccessQuery.class);
    hosts = mock(EnvironmentHostQueries.class);
    skills = mock(EnvironmentSkillsRoutingService.class);
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), false, true)));
    var boundary = new HttpBoundaryConfiguration(StrictHttpJsonMapperTestSupport.get());
    var conversion = new FormattingConversionService();
    boundary.addFormatters(conversion);
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new EnvironmentLocalResourcesController(access, hosts, skills))
            .setConversionService(conversion)
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setMessageConverters(
                new StringHttpMessageConverter(StandardCharsets.UTF_8),
                StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setControllerAdvice(
                new HttpBoundaryConfiguration.CanonicalUuidBinding(),
                new ProblemAdvice(new MessageService()))
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .build();
  }

  @Test
  void localRuntimesReturnsProbeArrayForTheOwner() throws Exception {
    when(hosts.ready(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(STAMP));
    when(hosts.localRuntimes(STAMP))
        .thenReturn(
            List.of(
                new EnvironmentLocalRuntimeDTO("claude", "2.1.0", true, true, true, null),
                new EnvironmentLocalRuntimeDTO("qoder", "", false, false, false, null)));

    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/local-runtimes"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].runtime").value("claude"))
        .andExpect(jsonPath("$[0].version").value("2.1.0"))
        .andExpect(jsonPath("$[0].installed").value(true))
        .andExpect(jsonPath("$[0].supported").value(true))
        .andExpect(jsonPath("$[0].nativeAgent").value(true))
        .andExpect(jsonPath("$[1].runtime").value("qoder"))
        .andExpect(jsonPath("$[1].version").value(""))
        .andExpect(jsonPath("$[1].installed").value(false))
        .andExpect(jsonPath("$[1].supported").value(false))
        .andExpect(jsonPath("$[1].nativeAgent").value(false));
    verify(hosts).localRuntimes(STAMP);
  }

  @Test
  void localRuntimesOfflineIsExplicit() throws Exception {
    when(hosts.ready(EnvironmentId.of(ENV_ID))).thenReturn(Optional.empty());

    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/local-runtimes"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("unavailable"))
        .andExpect(jsonPath("$.reason").value(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE));
    verifyNoInteractions(skills);
  }

  @Test
  void skillsForwardsOneValidatedJsonObjectAndReturnsItems() throws Exception {
    EnvironmentSkillsResultDTO result =
        new EnvironmentSkillsResultDTO(
            List.of(
                new EnvironmentSkillDTO(
                    "review", null, null, null, null, null, null, null, "installed")));
    when(skills.execute(eq(EnvironmentId.of(ENV_ID)), any(EnvironmentSkillsRequestDTO.class)))
        .thenReturn(result);

    mockMvc
        .perform(
            post("/api/platform/environments/" + ENV_ID + "/skills")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"action\":\"add\",\"repository\":\"https://example.test/repo.git\","
                        + "\"ref\":\"refs/heads/main\",\"commit\":\"abc\","
                        + "\"names\":[\"review\"],\"patterns\":[\"*\"],"
                        + "\"expected\":{\"review\":\"sha256:abc\"}}"))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.items[0].name").value("review"))
        .andExpect(jsonPath("$.items[0].status").value("installed"));

    ArgumentCaptor<EnvironmentSkillsRequestDTO> captured =
        ArgumentCaptor.forClass(EnvironmentSkillsRequestDTO.class);
    verify(skills).execute(eq(EnvironmentId.of(ENV_ID)), captured.capture());
    assertEquals(
        new EnvironmentSkillsRequestDTO(
            "add",
            "https://example.test/repo.git",
            "refs/heads/main",
            "abc",
            List.of("review"),
            List.of("*"),
            Map.of("review", "sha256:abc")),
        captured.getValue());
  }

  @Test
  void skillsAcceptsActionOnlyAndRejectsMalformedOrUnknownBodies() throws Exception {
    when(skills.execute(eq(EnvironmentId.of(ENV_ID)), any(EnvironmentSkillsRequestDTO.class)))
        .thenReturn(new EnvironmentSkillsResultDTO(List.of()));
    mockMvc
        .perform(
            post("/api/platform/environments/" + ENV_ID + "/skills")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"list\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));

    for (String body :
        List.of(
            "{",
            "null",
            "[]",
            "{\"repository\":\"https://example.test/repo.git\"}",
            "{\"action\":\"list\",\"extra\":1}",
            "{\"action\":\"list\",\"action\":\"list\"}",
            "{\"action\":1}",
            "{\"action\":\"list\",\"names\":[null]}",
            "{\"action\":\"list\",\"expected\":{\"review\":null}}")) {
      mockMvc
          .perform(
              post("/api/platform/environments/" + ENV_ID + "/skills")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void crossOwnerAndAdministratorCannotReadRuntimesOrManageSkills() throws Exception {
    StudioPrincipal admin = new StudioPrincipal(UUID.randomUUID(), "admin", StudioRole.ADMIN);
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), false, true)));

    mockMvc
        .perform(
            get("/api/platform/environments/" + ENV_ID + "/local-runtimes")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, admin))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("environment not found"));
    mockMvc
        .perform(
            post("/api/platform/environments/" + ENV_ID + "/skills")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"list\"}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("environment not found"));
    verifyNoInteractions(hosts, skills);
  }

  @Test
  void disabledOrDeletedOwnerIsHidden() throws Exception {
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), false, false)));
    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/local-runtimes"))
        .andExpect(status().isNotFound());
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), true, true)));
    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/local-runtimes"))
        .andExpect(status().isNotFound());
    verifyNoInteractions(hosts, skills);
  }
}
