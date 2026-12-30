package fun.fengwk.kkstudio.platform.catalog.skill.http;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.Map;

class SkillPackageControllerTest {
  @Test
  void writesUsePrincipalAndCarryVersionAndSecretPatch() throws Exception {
    var principal = new StudioPrincipal(42L, StudioRole.USER);
    var service = mock(SkillPackageService.class);
    var mvc =
        MockMvcBuilders.standaloneSetup(new SkillPackageController(service))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .build();
    String url = "/api/platform/skill-packages";
    String commit = "1".repeat(40);
    mvc.perform(
            post(url)
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal)
                .contentType("application/json")
                .content(
                    """
       {"packageId":"123","expectedVersion":"4","name":"tools","commitId":"%s",
        "includePatterns":["a*"],"env":{"KEY":{"operation":"CLEAR"}}}
       """
                        .formatted(commit)))
        .andExpect(status().isOk());
    verify(service)
        .save(
            42L,
            new SkillPackageSaveRequestDTO(
                123L,
                null,
                null,
                null,
                List.of("a*"),
                "tools",
                null,
                commit,
                4L,
                Map.of("KEY", SecretUpdate.clear())));
    mvc.perform(
            delete(url + "/123")
                .param("expectedVersion", "5")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
        .andExpect(status().isNoContent());
    verify(service).delete(42L, 123L, 5L);
  }
}
