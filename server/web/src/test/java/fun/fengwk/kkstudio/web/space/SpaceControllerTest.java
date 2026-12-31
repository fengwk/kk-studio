package fun.fengwk.kkstudio.web.space;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.BranchDeletion;
import fun.fengwk.kkstudio.studio.SpaceDirectory;
import fun.fengwk.kkstudio.studio.SpaceResourceProjection;
import fun.fengwk.kkstudio.studio.SpaceService;
import fun.fengwk.kkstudio.studio.SpaceSessionCreation;
import fun.fengwk.kkstudio.studio.SpaceSessions;
import fun.fengwk.kkstudio.studio.SpaceTreeProjection;
import fun.fengwk.kkstudio.studio.WorkbenchAssets;
import fun.fengwk.kkstudio.studio.dto.SpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO;
import fun.fengwk.kkstudio.studio.http.BranchDeletionController;
import fun.fengwk.kkstudio.studio.http.SpaceController;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.StrictJsonHttpMessageConverter;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Standalone HTTP coverage for each Space mapping and its request boundary. */
class SpaceControllerTest {
  private static final String BASE = "/api/spaces";
  private static final Long ACTOR_ID = 1L;
  private static final Long SPACE_ID = 2L;
  private static final Long TARGET_ID = 3L;
  private static final UUID KEY = UUID.fromString("00000000-0000-0000-0000-000000000004");
  private static final Long ENVIRONMENT_ID = 5L;
  private static final Long AGENT_ID = 6L;
  private static final Long ENTRY_ID = 7L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(ACTOR_ID, StudioRole.USER);

  private MockMvc mvc;
  private SpaceService spaces;
  private SpaceDirectory directory;
  private BranchDeletion deletion;
  private SpaceDirectoryInputs directoryInputs;
  private EnvironmentService environmentService;
  private AgentService agentService;
  private SpaceSessions sessions;
  private SpaceSessionCreation sessionCreation;
  private SpaceTreeProjection treeProjection;

  @BeforeEach
  void setUp() {
    spaces = mock(SpaceService.class);
    directory = mock(SpaceDirectory.class);
    deletion = mock(BranchDeletion.class);
    directoryInputs = mock(SpaceDirectoryInputs.class);
    environmentService = mock(EnvironmentService.class);
    agentService = mock(AgentService.class);
    sessions = mock(SpaceSessions.class);
    sessionCreation = mock(SpaceSessionCreation.class);
    treeProjection = mock(SpaceTreeProjection.class);

    var agentShares = mock(AgentShareService.class);
    var environmentShares = mock(EnvironmentShareService.class);
    var catalog = mock(AgentRepository.class);
    var agent = mock(Agent.class);
    when(agent.config()).thenReturn(mock(AgentConfig.Local.class));
    when(agent.cliPermissions()).thenReturn(List.of("READ"));
    when(catalog.getById(ACTOR_ID, AGENT_ID)).thenReturn(agent);
    var assets = new WorkbenchAssets(directoryInputs, agentShares, environmentShares, catalog);
    SpaceController controller =
        new SpaceController(
            spaces,
            directory,
            new SpaceResourceProjection(
                spaces, assets, directoryInputs, environmentService, agentService),
            sessions,
            sessionCreation,
            treeProjection);
    JsonMapper mapper = StrictHttpJsonMapperTestSupport.strictHttp();
    mvc =
        standaloneSetup(controller, new BranchDeletionController(deletion))
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setMessageConverters(new StrictJsonHttpMessageConverter(mapper))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();

    when(spaces.openWorkbench(ACTOR_ID)).thenReturn(List.of(space("Workbench")));
    when(spaces.create(ACTOR_ID, "Created")).thenReturn(space("Created"));
    when(spaces.rename(ACTOR_ID, SPACE_ID, 4L, "Renamed")).thenReturn(space("Renamed"));
    when(spaces.transfer(ACTOR_ID, SPACE_ID, TARGET_ID, 4L))
        .thenReturn(new SpaceService.Space(SPACE_ID, "Transferred", TARGET_ID, 5L));
    when(spaces.members(ACTOR_ID, SPACE_ID)).thenReturn(List.of(new SpaceService.Member(ACTOR_ID)));
    when(directoryInputs.enabledUsers())
        .thenReturn(List.of(new SpaceDirectoryInputs.User(ACTOR_ID, "alice")));
    when(directoryInputs.usersByIds(List.of(ACTOR_ID)))
        .thenReturn(List.of(new SpaceDirectoryInputs.User(ACTOR_ID, "alice")));
    when(environmentShares.borrowedIds(ACTOR_ID)).thenReturn(List.of(ENVIRONMENT_ID));
    when(directoryInputs.environments(ACTOR_ID, List.of(ENVIRONMENT_ID)))
        .thenReturn(List.of(new SpaceDirectoryInputs.Environment(ENVIRONMENT_ID, "dev", ACTOR_ID)));
    when(environmentService.connectionSummary(EnvironmentId.of(ENVIRONMENT_ID)))
        .thenReturn(
            new EnvironmentService.ConnectionSummary(
                new EnvironmentSummaryStatus(
                    EnvironmentStatus.READY, Instant.parse("2026-07-26T00:01:00Z")),
                List.of()));
    when(agentShares.borrowedIds(ACTOR_ID)).thenReturn(List.of(AGENT_ID));
    var agentKeys = List.of(new AgentSharedProjection.Key(ACTOR_ID, AGENT_ID));
    when(directoryInputs.agentCandidates(ACTOR_ID, List.of(AGENT_ID))).thenReturn(agentKeys);
    when(agentService.sharedProjections(agentKeys))
        .thenReturn(
            List.of(
                new AgentSharedProjection(
                    ACTOR_ID,
                    AGENT_ID,
                    "agent",
                    "description",
                    "local",
                    ENVIRONMENT_ID,
                    "claude",
                    null,
                    null)));
    when(treeProjection.project(ACTOR_ID, SPACE_ID))
        .thenReturn(
            new SpaceTreeDTO(
                List.of(),
                List.of(
                    new SpaceTreeDTO.Session(
                        TARGET_ID,
                        null,
                        0,
                        "Session",
                        List.of(
                            new SpaceTreeDTO.Thread(TARGET_ID, "main", "/work", ENTRY_ID, true)),
                        ENVIRONMENT_ID,
                        WorkspaceMode.EXISTING,
                        "/work",
                        ACTOR_ID))));
    when(directory.createFolder(any(), any(), any()))
        .thenReturn(new SpaceDirectory.Folder(TARGET_ID, null, "Folder", 0));
    when(sessionCreation.create(
            eq(ACTOR_ID), eq(SPACE_ID), eq(KEY), any(SpaceSessionCreateDTO.class)))
        .thenReturn(new SpaceSessionCreatedDTO(TARGET_ID, SPACE_ID));
    when(sessionCreation.branch(
            eq(ACTOR_ID), eq(SPACE_ID), eq(TARGET_ID), eq(KEY), any(SpaceBranchCreateDTO.class)))
        .thenReturn(new TurnReceipt(TARGET_ID, SPACE_ID, 2L, ENTRY_ID));
  }

  @Test
  void spacesAndMembershipRoutesBindTheirInputs() throws Exception {
    mvc.perform(get(BASE))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].title").value("Workbench"))
        .andExpect(jsonPath("$[0].version").value("3"));
    mvc.perform(
            post(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Created\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("Created"));
    mvc.perform(
            patch(BASE + "/" + SPACE_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Renamed\",\"expectedVersion\":\"4\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("Renamed"));
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/owner")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"" + TARGET_ID + "\",\"expectedVersion\":\"4\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.ownerUserId").value(TARGET_ID.toString()));
    mvc.perform(
            delete(BASE + "/" + SPACE_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Workbench\",\"expectedVersion\":\"4\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(get(BASE + "/" + SPACE_ID + "/members"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].username").value("alice"));
    mvc.perform(put(BASE + "/" + SPACE_ID + "/members/" + TARGET_ID)).andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/members/" + TARGET_ID)).andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/membership")).andExpect(status().isOk());

    verify(spaces).openWorkbench(ACTOR_ID);
    verify(spaces).create(ACTOR_ID, "Created");
    verify(spaces).rename(ACTOR_ID, SPACE_ID, 4L, "Renamed");
    verify(spaces).transfer(ACTOR_ID, SPACE_ID, TARGET_ID, 4L);
    verify(spaces).delete(ACTOR_ID, SPACE_ID, 4L, "Workbench");
    verify(spaces).putMember(ACTOR_ID, SPACE_ID, TARGET_ID);
    verify(spaces).removeMember(ACTOR_ID, SPACE_ID, TARGET_ID);
    verify(spaces).removeMember(ACTOR_ID, SPACE_ID, ACTOR_ID);
  }

  @Test
  void directoriesRequireMembershipAndProjectAssets() throws Exception {
    mvc.perform(get(BASE + "/" + SPACE_ID + "/user-directory"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(ACTOR_ID.toString()))
        .andExpect(jsonPath("$[0].username").value("alice"));
    mvc.perform(get(BASE + "/" + SPACE_ID + "/environments"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].name").value("dev"))
        .andExpect(jsonPath("$[0].ownerId").value(ACTOR_ID.toString()))
        .andExpect(jsonPath("$[0].status").value("READY"))
        .andExpect(jsonPath("$[0].statusExpiresAt").value(1785024060000.0));
    mvc.perform(get(BASE + "/" + SPACE_ID + "/agents"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(AGENT_ID.toString()))
        .andExpect(jsonPath("$[0].ownerId").value(ACTOR_ID.toString()))
        .andExpect(jsonPath("$[0].cliAvailable").value(false))
        .andExpect(jsonPath("$[0].name").value("agent"))
        .andExpect(jsonPath("$[0].environmentId").value(ENVIRONMENT_ID.toString()));
    verify(spaces, times(3)).requireMember(ACTOR_ID, SPACE_ID);
    verify(directoryInputs).enabledUsers();
    verify(directoryInputs, times(2)).environments(ACTOR_ID, List.of(ENVIRONMENT_ID));
    verify(environmentService).connectionSummary(EnvironmentId.of(ENVIRONMENT_ID));

    verify(directoryInputs).agentCandidates(ACTOR_ID, List.of(AGENT_ID));
    verify(agentService)
        .sharedProjections(List.of(new AgentSharedProjection.Key(ACTOR_ID, AGENT_ID)));
  }

  /** Intent: directory mutations receive nullable placement, and exact identifiers. */
  @Test
  void treeAndDirectoryRoutesBindPlacement() throws Exception {
    mvc.perform(get(BASE + "/" + SPACE_ID + "/tree"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.treeVersion").doesNotExist())
        .andExpect(jsonPath("$.sessions[0].threads[0].id").value(TARGET_ID.toString()))
        .andExpect(jsonPath("$.sessions[0].branches").doesNotExist());
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/folders")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Folder\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(TARGET_ID.toString()))
        .andExpect(jsonPath("$.treeVersion").doesNotExist());
    mvc.perform(
            patch(BASE + "/" + SPACE_ID + "/folders/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Renamed folder\",\"expectedName\":\"Folder\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/folders/" + TARGET_ID))
        .andExpect(status().isNoContent());
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/folders/" + TARGET_ID + "/position")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parentId\":null,\"expectedParentId\":null}"))
        .andExpect(status().isNoContent());
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/sessions/" + TARGET_ID + "/position")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"folderId\":null,\"expectedFolderId\":null}"))
        .andExpect(status().isNoContent());

    verify(treeProjection).project(ACTOR_ID, SPACE_ID);
    verify(directory)
        .createFolder(ACTOR_ID, SPACE_ID, new SpaceDirectory.CreateFolder(null, "Folder"));
    verify(directory)
        .renameFolder(
            ACTOR_ID, SPACE_ID, new SpaceDirectory.Rename(TARGET_ID, "Renamed folder", "Folder"));
    verify(directory).deleteFolder(ACTOR_ID, SPACE_ID, TARGET_ID);
    verify(directory)
        .moveFolder(ACTOR_ID, SPACE_ID, new SpaceDirectory.Move(TARGET_ID, null, null, null, null));
    verify(directory)
        .moveSession(
            ACTOR_ID, SPACE_ID, new SpaceDirectory.Move(TARGET_ID, null, null, null, null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"confirmation\":\"Session/main\"}", "{\"lastBranch\":\"true\"}"})
  void branchDeletionRequiresExplicitScope(String body) throws Exception {
    mvc.perform(
            delete(BASE + "/" + SPACE_ID + "/threads/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(DomainErrorCode.VALIDATION.code()));
    verifyNoInteractions(deletion);
  }

  /**
   * Intent: required session inputs and idempotency headers are deserialized into the collaborator
   * DTOs.
   */
  @Test
  void sessionRoutesBindCompleteRequests() throws Exception {
    SpaceSessionCreateDTO sessionRequest =
        new SpaceSessionCreateDTO(
            "First session",
            null,
            ENVIRONMENT_ID,
            "/workspace",
            WorkspaceMode.EXISTING,
            AGENT_ID,
            List.of(new TextDTO("Please inspect this project.")));
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/sessions")
                .header("Idempotency-Key", KEY.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"title\":\"First session\",\"folderId\":null,\"environmentId\":\""
                        + ENVIRONMENT_ID
                        + "\",\"workspaceMode\":\"EXISTING\",\"cwd\":\"/workspace\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Please inspect this project.\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionId").value(TARGET_ID.toString()));

    SpaceBranchCreateDTO branchRequest =
        new SpaceBranchCreateDTO(
            "Review branch",
            ENTRY_ID,
            null,
            AGENT_ID,
            List.of(new TextDTO("Try another approach.")),
            false);
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/threads/" + TARGET_ID + "/branches")
                .header("Idempotency-Key", KEY.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"title\":\"Review branch\",\"expectedHeadEntryId\":\""
                        + ENTRY_ID
                        + "\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Try another approach.\"}],\"useCurrentFiles\":false}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commandSequence").value(2));

    mvc.perform(
            patch(BASE + "/" + SPACE_ID + "/sessions/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Session renamed\",\"expectedTitle\":\"Session\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(
            delete(BASE + "/" + SPACE_ID + "/threads/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmation\":\"Session/main\",\"lastBranch\":true}"))
        .andExpect(status().isNoContent());

    verify(sessionCreation).create(ACTOR_ID, SPACE_ID, KEY, sessionRequest);
    verify(sessionCreation).branch(ACTOR_ID, SPACE_ID, TARGET_ID, KEY, branchRequest);
    verify(sessions)
        .rename(
            ACTOR_ID, SPACE_ID, new SpaceDirectory.Rename(TARGET_ID, "Session renamed", "Session"));
    verify(deletion).delete(ACTOR_ID, SPACE_ID, TARGET_ID, "Session/main", true);
  }

  @Test
  void invalidKeyAndFolderIdReturnProblemJson() throws Exception {
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/sessions")
                .header("Idempotency-Key", "not-a-uuid")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"title\":\"First session\",\"folderId\":null,\"environmentId\":\""
                        + ENVIRONMENT_ID
                        + "\",\"workspaceMode\":\"EXISTING\",\"cwd\":\"/workspace\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Please inspect this project.\"}]}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value(DomainErrorCode.VALIDATION.code()));

    mvc.perform(delete(BASE + "/" + SPACE_ID + "/folders/0"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(400));
  }

  @Test
  void unavailableWorkspaceCommitMapsToHttp409Reason() throws Exception {
    when(sessionCreation.branch(eq(ACTOR_ID), eq(SPACE_ID), eq(TARGET_ID), eq(KEY), any()))
        .thenThrow(
            DomainException.conflict(
                "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace commit is unavailable"));

    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/threads/" + TARGET_ID + "/branches")
                .header("Idempotency-Key", KEY.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"title\":\"Historical\",\"turnEndEntryId\":\""
                        + ENTRY_ID
                        + "\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Try\"}],\"useCurrentFiles\":false}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("WORKSPACE_COMMIT_UNAVAILABLE"));
  }

  private static SpaceService.Space space(String title) {
    return new SpaceService.Space(SPACE_ID, title, ACTOR_ID, 3L);
  }
}
