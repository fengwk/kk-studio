package fun.fengwk.kkstudio.platform.catalog.http;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;

import java.util.List;
import java.util.UUID;

/** Confirms provider HTTP requests are scoped by the authenticated principal. */
class ProviderControllerTest {

  private final UUID ownerUserId = UUID.randomUUID();
  private final StudioPrincipal principal =
      new StudioPrincipal(ownerUserId, "provider-owner", StudioRole.USER);
  private final ProviderService providerService = mock(ProviderService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new ProviderController(providerService))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .build();

  @Test
  void listPassesAuthenticatedOwnerToService() throws Exception {
    when(providerService.listProviders(ownerUserId)).thenReturn(List.of());

    mvc.perform(
            get("/api/platform/providers")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal))
        .andExpect(status().isOk());

    verify(providerService).listProviders(ownerUserId);
  }
}
