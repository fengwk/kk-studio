package fun.fengwk.kkstudio.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.chatspace.ChatSpaceMerges;
import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildPreviewDTO;
import fun.fengwk.kkstudio.chatspace.http.ChatSpaceMergeController;
import fun.fengwk.kkstudio.chatspace.http.ChatSpaceWorkspaceController;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.List;
import java.util.UUID;

class ChatSpaceWorkspaceHttpTest {
  private static final String WORKSPACE = "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace";
  private static final StudioPrincipal ACTOR = new StudioPrincipal(1L, StudioRole.USER);
  private static final Long SPACE = 9_007_199_254_740_993L;
  private static final Long THREAD = 9_007_199_254_740_995L;
  private static final UUID CONFIRMATION = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

  private final ChatSpaceWorkspaces workspaces = mock(ChatSpaceWorkspaces.class);
  private final ChatSpaceMerges merges = mock(ChatSpaceMerges.class);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    var conversion = new DefaultFormattingConversionService();
    new HttpBoundaryConfiguration(StrictHttpJsonMapperTestSupport.get()).addFormatters(conversion);
    mvc =
        MockMvcBuilders.standaloneSetup(
                new ChatSpaceWorkspaceController(workspaces), new ChatSpaceMergeController(merges))
            .setControllerAdvice(
                new HttpBoundaryConfiguration.CanonicalUuidBinding(),
                new ProblemAdvice(new MessageService()))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setConversionService(conversion)
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, ACTOR))
            .build();
  }

  @Test
  void rebuildAcceptsOnlyThePreviewTokenAndReturnsExactDecimalIds() throws Exception {
    when(workspaces.preview(ACTOR.userId(), SPACE, THREAD))
        .thenReturn(
            new ChatSpaceWorkspaceRebuildPreviewDTO(
                CONFIRMATION,
                THREAD,
                2L,
                3L,
                "/workspace",
                "THREAD_BRANCH_MISSING",
                List.of(THREAD)));
    when(workspaces.rebuild(ACTOR.userId(), SPACE, THREAD, CONFIRMATION))
        .thenReturn(
            new ChatSpaceThreadWorkspaceDTO(
                WorkspaceMode.MANAGED, "/workspace", "sha", null, false));

    mvc.perform(post(WORKSPACE + "/rebuild-confirmation", SPACE, THREAD))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.confirmation").value(CONFIRMATION.toString()))
        .andExpect(jsonPath("$.threadId").isString())
        .andExpect(jsonPath("$.threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.threads[0]").isString())
        .andExpect(jsonPath("$.threads[0]").value(THREAD.toString()));
    mvc.perform(
            post(WORKSPACE + "/rebuild", SPACE, THREAD)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmation\":\"" + CONFIRMATION + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commit").value("sha"));
  }

  @Test
  void invalidWorkspacePathsAndLegacyConfirmationAreRejectedBeforeTheServices() throws Exception {
    for (String invalid : List.of("0", "01", "9223372036854775808")) {
      mvc.perform(post(WORKSPACE + "/rebuild-confirmation", SPACE, invalid))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(get(WORKSPACE + "/checkpoints/0", SPACE, THREAD))
        .andExpect(status().isBadRequest());
    mvc.perform(get(WORKSPACE + "/merge", SPACE, 0)).andExpect(status().isBadRequest());
    for (String body : List.of("{\"confirm\":true}", "{\"confirmation\":true}", "{}")) {
      mvc.perform(
              post(WORKSPACE + "/rebuild", SPACE, THREAD)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isBadRequest());
    }
    verifyNoInteractions(workspaces, merges);
  }

  @Test
  void mergeBindsBothHeadsAndTheUuidIdempotencyKey() throws Exception {
    Long source = 9_007_199_254_740_994L;
    Long sourceHead = 9_007_199_254_740_997L;
    Long targetHead = 9_007_199_254_740_999L;
    var request = new ChatSpaceMergeCreateDTO(source, sourceHead, targetHead, "Merge");
    when(merges.start(ACTOR.userId(), SPACE, THREAD, CONFIRMATION, request))
        .thenReturn(
            new ChatSpaceMergeDTO(
                4L, source, THREAD, ChatSpaceMergeStatus.PREPARING, null, null, null, null));
    mvc.perform(
            post(WORKSPACE + "/merge", SPACE, THREAD)
                .header("Idempotency-Key", CONFIRMATION.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"sourceThreadId":"%d","sourceHeadEntryId":"%d","targetHeadEntryId":"%d","instructions":"Merge"}
                    """
                        .formatted(source, sourceHead, targetHead)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sourceThreadId").isString())
        .andExpect(jsonPath("$.sourceThreadId").value(source.toString()))
        .andExpect(jsonPath("$.status").value("PREPARING"));
  }
}
