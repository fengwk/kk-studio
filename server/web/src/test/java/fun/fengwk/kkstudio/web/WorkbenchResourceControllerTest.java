package fun.fengwk.kkstudio.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.studio.ChatSpaceResourceProjection;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.studio.workbench.WorkbenchResourceController;

import java.util.List;

class WorkbenchResourceControllerTest {
  @Test
  void listsResourcesForTheSignedInUserWithoutASpace() throws Exception {
    var actor = new StudioPrincipal(7L, StudioRole.USER);
    var resources = mock(ChatSpaceResourceProjection.class);
    when(resources.environments(7L))
        .thenReturn(
            List.of(
                new ChatSpaceEnvironmentDTO(
                    11L, "dev", 9L, EnvironmentStatus.READY, null, List.of())));
    when(resources.agents(7L))
        .thenReturn(
            List.of(
                new ChatSpaceAgentDTO(
                    12L,
                    9L,
                    true,
                    List.of("READ"),
                    "helper",
                    null,
                    "builtin",
                    null,
                    null,
                    null,
                    null)));
    var mvc =
        standaloneSetup(new WorkbenchResourceController(resources))
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, actor))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setMessageConverters(
                new StrictJsonHttpMessageConverter(StrictHttpJsonMapperTestSupport.strictHttp()))
            .build();
    mvc.perform(get("/api/workbench/environments"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value("11"))
        .andExpect(jsonPath("$[0].ownerId").value("9"));
    mvc.perform(get("/api/workbench/agents"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value("12"))
        .andExpect(jsonPath("$[0].cliPermissions[0]").value("READ"));
  }
}
