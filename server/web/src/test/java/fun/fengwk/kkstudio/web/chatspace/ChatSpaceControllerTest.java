package fun.fengwk.kkstudio.web.chatspace;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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

import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectory;
import fun.fengwk.kkstudio.chatspace.ChatSpaceResourceProjection;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessions;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.http.ChatSpaceController;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.StrictJsonHttpMessageConverter;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Standalone HTTP coverage for each ChatSpace mapping and its request boundary. */
class ChatSpaceControllerTest {
  private static final String BASE = "/api/chat-spaces";
  private static final Long ACTOR_ID = 1L;
  private static final Long SPACE_ID = 2L;
  private static final Long TARGET_ID = 3L;
  private static final UUID KEY = UUID.fromString("00000000-0000-0000-0000-000000000004");
  private static final Long ENVIRONMENT_ID = 5L;
  private static final Long AGENT_ID = 6L;
  private static final Long ENTRY_ID = 7L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(ACTOR_ID, StudioRole.USER);

  private MockMvc mvc;
  private ChatSpaceService spaces;
  private ChatSpaceDirectory directory;
  private ChatSpaceShares shares;
  private SpaceDirectoryInputs directoryInputs;
  private EnvironmentService environmentService;
  private AgentService agentService;
  private ChatSpaceSessions sessions;
  private ChatSpaceSessionCreation sessionCreation;
  private ChatSpaceTreeProjection treeProjection;

  @BeforeEach
  void setUp() {
    spaces = mock(ChatSpaceService.class);
    directory = mock(ChatSpaceDirectory.class);
    shares = mock(ChatSpaceShares.class);
    directoryInputs = mock(SpaceDirectoryInputs.class);
    environmentService = mock(EnvironmentService.class);
    agentService = mock(AgentService.class);
    sessions = mock(ChatSpaceSessions.class);
    sessionCreation = mock(ChatSpaceSessionCreation.class);
    treeProjection = mock(ChatSpaceTreeProjection.class);

    ChatSpaceController controller =
        new ChatSpaceController(
            spaces,
            directory,
            shares,
            new ChatSpaceResourceProjection(
                spaces, shares, directoryInputs, environmentService, agentService),
            sessions,
            sessionCreation,
            treeProjection);
    JsonMapper mapper = StrictHttpJsonMapperTestSupport.strictHttp();
    mvc =
        standaloneSetup(controller)
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setMessageConverters(new StrictJsonHttpMessageConverter(mapper))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();

    when(spaces.openWorkbench(ACTOR_ID, "My ChatSpace")).thenReturn(List.of(space("Workbench")));
    when(spaces.create(ACTOR_ID, "Created")).thenReturn(space("Created"));
    when(spaces.rename(ACTOR_ID, SPACE_ID, 4L, "Renamed")).thenReturn(space("Renamed"));
    when(spaces.setArchived(ACTOR_ID, SPACE_ID, 4L, true)).thenReturn(space("Archived"));
    when(spaces.members(ACTOR_ID, SPACE_ID))
        .thenReturn(List.of(new ChatSpaceService.Member(ACTOR_ID, Role.OWNER)));
    when(directoryInputs.enabledUsers())
        .thenReturn(List.of(new SpaceDirectoryInputs.User(ACTOR_ID, "alice")));
    when(directoryInputs.usersByIds(List.of(ACTOR_ID)))
        .thenReturn(List.of(new SpaceDirectoryInputs.User(ACTOR_ID, "alice")));
    when(shares.sharedEnvironments(ACTOR_ID, SPACE_ID)).thenReturn(List.of(ENVIRONMENT_ID));
    when(directoryInputs.environments(ACTOR_ID, List.of(ENVIRONMENT_ID)))
        .thenReturn(List.of(new SpaceDirectoryInputs.Environment(ENVIRONMENT_ID, "dev", ACTOR_ID)));
    when(environmentService.connectionSummary(EnvironmentId.of(ENVIRONMENT_ID)))
        .thenReturn(
            new EnvironmentService.ConnectionSummary(
                new EnvironmentSummaryStatus(
                    EnvironmentStatus.READY, Instant.parse("2026-07-26T00:01:00Z")),
                List.of()));
    when(shares.sharedAgents(ACTOR_ID, SPACE_ID)).thenReturn(List.of(AGENT_ID));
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
            new ChatSpaceTreeDTO(
                List.of(),
                List.of(
                    new ChatSpaceTreeDTO.Session(
                        TARGET_ID,
                        null,
                        0,
                        "Session",
                        List.of(new ChatSpaceTreeDTO.Thread(TARGET_ID, "main", "/work")),
                        ENVIRONMENT_ID,
                        WorkspaceMode.EXISTING,
                        "/work",
                        ACTOR_ID))));
    when(directory.createGroup(any(), any(), any()))
        .thenReturn(new ChatSpaceDirectory.Group(TARGET_ID, null, "Group", 0));
    when(sessionCreation.create(
            eq(ACTOR_ID), eq(SPACE_ID), eq(KEY), any(ChatSpaceSessionCreateDTO.class)))
        .thenReturn(new ChatSpaceSessionCreatedDTO(TARGET_ID, SPACE_ID));
    when(sessionCreation.branch(
            eq(ACTOR_ID),
            eq(SPACE_ID),
            eq(TARGET_ID),
            eq(KEY),
            any(ChatSpaceBranchCreateDTO.class)))
        .thenReturn(new TurnReceipt(TARGET_ID, SPACE_ID, 2L, ENTRY_ID));
  }

  /** Intent: exercise the space and membership routes with their version and role values. */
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
            put(BASE + "/" + SPACE_ID + "/archive")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"archived\":true,\"expectedVersion\":\"4\"}"))
        .andExpect(status().isOk());
    mvc.perform(get(BASE + "/" + SPACE_ID + "/members"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].username").value("alice"));
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/members/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/members/" + TARGET_ID)).andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/membership")).andExpect(status().isOk());

    verify(spaces).openWorkbench(ACTOR_ID, "My ChatSpace");
    verify(spaces).create(ACTOR_ID, "Created");
    verify(spaces).rename(ACTOR_ID, SPACE_ID, 4L, "Renamed");
    verify(spaces).setArchived(ACTOR_ID, SPACE_ID, 4L, true);
    verify(spaces).putMember(ACTOR_ID, SPACE_ID, TARGET_ID, Role.MEMBER);
    verify(spaces).removeMember(ACTOR_ID, SPACE_ID, TARGET_ID);
    verify(spaces).removeMember(ACTOR_ID, SPACE_ID, ACTOR_ID);
  }

  /**
   * Intent: directory projections and all four asset-sharing mutations use the requested asset
   * kind.
   */
  @Test
  void directoryAndSharingRoutesProjectAndMutateAssets() throws Exception {
    mvc.perform(get(BASE + "/" + SPACE_ID + "/user-directory"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(ACTOR_ID.toString()))
        .andExpect(jsonPath("$[0].username").value("alice"));
    mvc.perform(get(BASE + "/" + SPACE_ID + "/environments"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].name").value("dev"))
        .andExpect(jsonPath("$[0].sharedInSpace").value(true))
        .andExpect(jsonPath("$[0].status").value("READY"))
        .andExpect(jsonPath("$[0].statusExpiresAt").value(1785024060000.0));
    mvc.perform(get(BASE + "/" + SPACE_ID + "/agents"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(AGENT_ID.toString()))
        .andExpect(jsonPath("$[0].ownerId").value(ACTOR_ID.toString()))
        .andExpect(jsonPath("$[0].sharedInSpace").value(true))
        .andExpect(jsonPath("$[0].name").value("agent"))
        .andExpect(jsonPath("$[0].environmentId").value(ENVIRONMENT_ID.toString()));
    mvc.perform(put(BASE + "/" + SPACE_ID + "/environments/" + ENVIRONMENT_ID))
        .andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/environments/" + ENVIRONMENT_ID))
        .andExpect(status().isOk());
    mvc.perform(put(BASE + "/" + SPACE_ID + "/agents/" + AGENT_ID)).andExpect(status().isOk());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/agents/" + AGENT_ID)).andExpect(status().isOk());

    verify(spaces).requireMember(ACTOR_ID, SPACE_ID);
    verify(directoryInputs).enabledUsers();
    verify(shares).sharedEnvironments(ACTOR_ID, SPACE_ID);
    verify(directoryInputs).environments(ACTOR_ID, List.of(ENVIRONMENT_ID));
    verify(environmentService).connectionSummary(EnvironmentId.of(ENVIRONMENT_ID));
    verify(shares).sharedAgents(ACTOR_ID, SPACE_ID);
    verify(directoryInputs).agentCandidates(ACTOR_ID, List.of(AGENT_ID));
    verify(agentService)
        .sharedProjections(List.of(new AgentSharedProjection.Key(ACTOR_ID, AGENT_ID)));
    verify(shares).share(ACTOR_ID, SPACE_ID, AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    verify(shares).unshare(ACTOR_ID, SPACE_ID, AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    verify(shares).share(ACTOR_ID, SPACE_ID, AssetKind.AGENT, AGENT_ID);
    verify(shares).unshare(ACTOR_ID, SPACE_ID, AssetKind.AGENT, AGENT_ID);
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
            post(BASE + "/" + SPACE_ID + "/groups")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Group\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(TARGET_ID.toString()))
        .andExpect(jsonPath("$.treeVersion").doesNotExist());
    mvc.perform(
            patch(BASE + "/" + SPACE_ID + "/groups/" + TARGET_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Renamed group\",\"expectedName\":\"Group\"}"))
        .andExpect(status().isNoContent());
    mvc.perform(delete(BASE + "/" + SPACE_ID + "/groups/" + TARGET_ID))
        .andExpect(status().isNoContent());
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/groups/" + TARGET_ID + "/position")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parentId\":null,\"expectedParentId\":null}"))
        .andExpect(status().isNoContent());
    mvc.perform(
            put(BASE + "/" + SPACE_ID + "/sessions/" + TARGET_ID + "/position")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groupId\":null,\"expectedGroupId\":null}"))
        .andExpect(status().isNoContent());

    verify(treeProjection).project(ACTOR_ID, SPACE_ID);
    verify(directory)
        .createGroup(ACTOR_ID, SPACE_ID, new ChatSpaceDirectory.CreateGroup(null, "Group"));
    verify(directory)
        .renameGroup(
            ACTOR_ID, SPACE_ID, new ChatSpaceDirectory.Rename(TARGET_ID, "Renamed group", "Group"));
    verify(directory).deleteGroup(ACTOR_ID, SPACE_ID, TARGET_ID);
    verify(directory)
        .moveGroup(
            ACTOR_ID, SPACE_ID, new ChatSpaceDirectory.Move(TARGET_ID, null, null, null, null));
    verify(directory)
        .moveSession(
            ACTOR_ID, SPACE_ID, new ChatSpaceDirectory.Move(TARGET_ID, null, null, null, null));
  }

  @Test
  void restoreTrashForwardsExplicitRootOrExactParentId() throws Exception {
    String restore = BASE + "/" + SPACE_ID + "/trash/" + TARGET_ID + "/restore";
    mvc.perform(
            post(restore).contentType(MediaType.APPLICATION_JSON).content("{\"parentId\":null}"))
        .andExpect(status().isNoContent());
    verify(sessions).restore(ACTOR_ID, SPACE_ID, new ChatSpaceSessions.Restore(TARGET_ID, null));

    mvc.perform(
            post(restore)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parentId\":\"9223372036854775807\"}"))
        .andExpect(status().isNoContent());
    verify(sessions)
        .restore(ACTOR_ID, SPACE_ID, new ChatSpaceSessions.Restore(TARGET_ID, Long.MAX_VALUE));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{}", "{\"parentId\":4}", "{\"parentId\":\"04\"}", "{\"parentId\":\"-1\"}"})
  void restoreTrashRejectsMissingOrMalformedParentBeforeDispatch(String body) throws Exception {
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/trash/" + TARGET_ID + "/restore")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value(DomainErrorCode.VALIDATION.code()));
    verifyNoInteractions(sessions);
  }

  /**
   * Intent: required session inputs and idempotency headers are deserialized into the collaborator
   * DTOs.
   */
  @Test
  void sessionRoutesBindCompleteRequests() throws Exception {
    ChatSpaceSessionCreateDTO sessionRequest =
        new ChatSpaceSessionCreateDTO(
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
                    "{\"title\":\"First session\",\"groupId\":null,\"environmentId\":\""
                        + ENVIRONMENT_ID
                        + "\",\"workspaceMode\":\"EXISTING\",\"cwd\":\"/workspace\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Please inspect this project.\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionId").value(TARGET_ID.toString()));

    ChatSpaceBranchCreateDTO branchRequest =
        new ChatSpaceBranchCreateDTO(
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
            delete(BASE + "/" + SPACE_ID + "/sessions/" + TARGET_ID)
                .param("expectedGroupId", "root"))
        .andExpect(status().isNoContent());

    verify(sessionCreation).create(ACTOR_ID, SPACE_ID, KEY, sessionRequest);
    verify(sessionCreation).branch(ACTOR_ID, SPACE_ID, TARGET_ID, KEY, branchRequest);
    verify(sessions)
        .rename(
            ACTOR_ID,
            SPACE_ID,
            new ChatSpaceDirectory.Rename(TARGET_ID, "Session renamed", "Session"));
    verify(sessions).remove(ACTOR_ID, SPACE_ID, new ChatSpaceSessions.Remove(TARGET_ID, null));
  }

  /**
   * Intent: malformed idempotency input and missing required query parameters use the real problem
   * advice contract.
   */
  @Test
  void invalidKeyGroupIdAndMissingQueryParameterReturnProblemJson() throws Exception {
    mvc.perform(
            post(BASE + "/" + SPACE_ID + "/sessions")
                .header("Idempotency-Key", "not-a-uuid")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"title\":\"First session\",\"groupId\":null,\"environmentId\":\""
                        + ENVIRONMENT_ID
                        + "\",\"workspaceMode\":\"EXISTING\",\"cwd\":\"/workspace\",\"agentId\":\""
                        + AGENT_ID
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Please inspect this project.\"}]}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value(DomainErrorCode.VALIDATION.code()));

    mvc.perform(delete(BASE + "/" + SPACE_ID + "/sessions/" + TARGET_ID))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.detail").value("expectedGroupId is required"));
    verifyNoInteractions(sessions);

    mvc.perform(delete(BASE + "/" + SPACE_ID + "/groups/0"))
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

  private static ChatSpaceService.Space space(String title) {
    return new ChatSpaceService.Space(SPACE_ID, title, ACTOR_ID, null, 3L);
  }
}
