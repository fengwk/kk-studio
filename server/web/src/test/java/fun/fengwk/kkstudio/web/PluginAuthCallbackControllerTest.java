package fun.fengwk.kkstudio.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;

import java.net.URI;

class PluginAuthCallbackControllerTest {

  @Test
  void browserReturnWorksWithoutSessionAndRedirectsWithoutQuery() throws Exception {
    var management = mock(PluginManagementService.class);
    var mvc = MockMvcBuilders.standaloneSetup(new PluginAuthCallbackController(management)).build();
    String callback =
        "https://studio.example.invalid/plugin-auth/demo/callback?state=synthetic&code=fixture%2Bcode";
    mvc.perform(
            get(URI.create(callback))
                .with(
                    request -> {
                      request.setServerPort(443);
                      return request;
                    }))
        .andExpect(status().isSeeOther())
        .andExpect(header().string("Location", "/plugin-auth/return"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"))
        .andExpect(content().string(""));
    verify(management).acceptAuthCallback("demo", "synthetic", callback);
  }

  @Test
  void duplicateStateAndHeadAreNotProcessed() throws Exception {
    var management = mock(PluginManagementService.class);
    var mvc = MockMvcBuilders.standaloneSetup(new PluginAuthCallbackController(management)).build();
    mvc.perform(get("/plugin-auth/demo/callback?state=one&state=two"))
        .andExpect(status().isSeeOther());
    mvc.perform(head("/plugin-auth/demo/callback?state=one")).andExpect(status().isSeeOther());
    verifyNoInteractions(management);
  }
}
