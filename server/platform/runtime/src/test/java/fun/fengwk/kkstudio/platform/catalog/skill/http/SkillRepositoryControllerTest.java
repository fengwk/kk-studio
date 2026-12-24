package fun.fengwk.kkstudio.platform.catalog.skill.http;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalConfirmationDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 路由、请求绑定与当前用户作用域。 */
class SkillRepositoryControllerTest {

  private static final String PATH = "/api/platform/skill-repositories";

  private final UUID owner = UUID.randomUUID();
  private final UUID repositoryId = UUID.randomUUID();
  private final UUID skillId = UUID.randomUUID();
  private final UUID agentId = UUID.randomUUID();
  private final SkillLibraryService service = mock(SkillLibraryService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new SkillRepositoryController(service))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .defaultRequest(
              get("/")
                  .requestAttr(
                      StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                      new StudioPrincipal(owner, "skill-owner", StudioRole.USER)))
          .build();

  @Test
  void listsRepositoriesWithTheirSkills() throws Exception {
    when(service.list(owner)).thenReturn(List.of(repository()));

    mvc.perform(get(PATH))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(repositoryId.toString()))
        .andExpect(jsonPath("$[0].accessToken.configured").value(true))
        .andExpect(jsonPath("$[0].skills[0].id").value(skillId.toString()))
        .andExpect(jsonPath("$[0].skills[0].path").value("a"));
  }

  @Test
  void previewsWithTheSubmittedCredentialOperation() throws Exception {
    when(service.preview(
            owner,
            new SkillRepositoryPreviewRequestDTO(
                null, "owner/repo", null, new SecretUpdate(SecretUpdate.Operation.SET, "value"))))
        .thenReturn(
            new SkillRepositoryPreviewDTO(
                null, "https://github.com/owner/repo.git", "main", "commit", null, List.of()));

    mvc.perform(
            post(PATH + "/preview")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"repository":"owner/repo","accessToken":{"operation":"SET","value":"value"}}
                    """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commitId").value("commit"));
  }

  @Test
  void savesTheConfirmedSelectionAndReportsDeletionWithoutContent() throws Exception {
    when(service.save(owner, saveRequest(List.of("a")))).thenReturn(Optional.of(repository()));
    when(service.save(owner, saveRequest(List.of()))).thenReturn(Optional.empty());

    mvc.perform(save("[\"a\"]"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(repositoryId.toString()));
    mvc.perform(save("[]")).andExpect(status().isNoContent()).andExpect(content().string(""));
  }

  private RequestBuilder save(String selectedPaths) {
    return post(PATH)
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            """
            {"repositoryId":"%s","commitId":"commit","expectedVersion":3,"selectedPaths":%s,
             "confirmedRemovals":[{"skillId":"%s","agentIds":["%s"]}]}
            """
                .formatted(repositoryId, selectedPaths, skillId, agentId));
  }

  private SkillRepositorySaveRequestDTO saveRequest(List<String> selectedPaths) {
    return new SkillRepositorySaveRequestDTO(
        repositoryId,
        null,
        null,
        null,
        "commit",
        3L,
        selectedPaths,
        List.of(new SkillRemovalConfirmationDTO(skillId, List.of(agentId))));
  }

  private SkillRepositoryDTO repository() {
    return new SkillRepositoryDTO(
        repositoryId,
        "https://github.com/owner/repo.git",
        "main",
        SecretConfiguredDTO.of(true),
        "commit",
        3L,
        List.of(new SkillDTO(skillId, "a", "alpha", "about alpha")),
        Instant.EPOCH,
        Instant.EPOCH);
  }
}
