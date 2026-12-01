package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;

import java.util.UUID;

/**
 * Verifies administrative workspace management and product membership at the real HTTP boundary.
 */
class WorkspaceAdminHttpIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String PASSWORD = "workspace-admin-http-test-password";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter filter;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;

  private MockMvc mvc;
  private Cookie adminCookie;
  private Cookie memberCookie;
  private UUID adminId;

  @BeforeEach
  void configure() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    var adminLogin =
        accounts.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    adminCookie = cookie(adminLogin.token());
    adminId = adminLogin.user().id();
  }

  @Test
  void adminManagesZeroMemberWorkspaceWithoutImplicitProductAccess() throws Exception {
    mvc.perform(admin(get("/api/admin/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").doesNotExist());

    var created =
        json(
            mvc.perform(
                    write(
                        post("/api/admin/workspaces"),
                        UUID.randomUUID().toString(),
                        "{\"title\":\"Managed workspace\",\"rootFolderName\":\"Root\","
                            + "\"defaultAgentName\":\"default-assistant\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Managed workspace"))
                .andExpect(jsonPath("$.version").value("0"))
                .andReturn());
    UUID workspaceId = UUID.fromString(created.path("id").asText());
    String adminWorkspace = "/api/admin/workspaces/" + workspaceId;
    String members = adminWorkspace + "/members";
    String productWorkspace = "/api/workspaces/" + workspaceId;

    mvc.perform(admin(get("/api/admin/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(workspaceId.toString()));
    mvc.perform(admin(get(members)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").doesNotExist());
    mvc.perform(admin(get("/api/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").doesNotExist());
    mvc.perform(admin(get(productWorkspace + "/tree"))).andExpect(status().isNotFound());

    // An empty patch must not consume the version used by the next valid change.
    mvc.perform(write(patch(adminWorkspace), "{\"expectedVersion\":\"0\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.reason").value("INVALID_ARGUMENT"));
    mvc.perform(
            write(patch(adminWorkspace), "{\"expectedVersion\":\"0\",\"defaultAgentName\":null}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("1"))
        .andExpect(jsonPath("$.defaultAgentName").doesNotExist());

    String adminMember = members + "/" + adminId;
    mvc.perform(admin(put(adminMember))).andExpect(status().isNoContent());
    mvc.perform(admin(put(adminMember))).andExpect(status().isNoContent());
    JsonNode adminMemberSummary =
        json(mvc.perform(admin(get(members))).andExpect(status().isOk()).andReturn());
    assertEquals(1, adminMemberSummary.size());
    assertEquals(adminId.toString(), adminMemberSummary.get(0).path("userId").asText());
    assertEquals(
        WebAccountTestFixture.ADMIN_USERNAME, adminMemberSummary.get(0).path("username").asText());
    assertTrue(adminMemberSummary.get(0).path("enabled").asBoolean());
    assertEquals(3, adminMemberSummary.get(0).size());
    mvc.perform(admin(get("/api/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(workspaceId.toString()));
    mvc.perform(admin(get(productWorkspace + "/tree"))).andExpect(status().isOk());

    mvc.perform(admin(delete(adminMember))).andExpect(status().isNoContent());
    mvc.perform(admin(delete(adminMember))).andExpect(status().isNoContent());
    mvc.perform(admin(get("/api/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").doesNotExist());
    mvc.perform(admin(get(productWorkspace + "/tree"))).andExpect(status().isNotFound());

    String username = "workspace-member-" + UUID.randomUUID().toString().substring(0, 8);
    UUID memberId = accounts.create(username, PASSWORD, StudioRole.USER).id();
    memberCookie = cookie(accounts.login(username, PASSWORD).token());
    String memberPath = members + "/" + memberId;
    mvc.perform(admin(put(memberPath))).andExpect(status().isNoContent());
    mvc.perform(admin(put(memberPath))).andExpect(status().isNoContent());
    JsonNode memberSummary =
        json(mvc.perform(admin(get(members))).andExpect(status().isOk()).andReturn());
    assertEquals(1, memberSummary.size());
    assertEquals(memberId.toString(), memberSummary.get(0).path("userId").asText());
    assertEquals(username, memberSummary.get(0).path("username").asText());
    assertEquals(3, memberSummary.get(0).size());
    mvc.perform(member(get("/api/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(workspaceId.toString()));
    mvc.perform(member(get(productWorkspace + "/tree"))).andExpect(status().isOk());

    mvc.perform(admin(delete(memberPath))).andExpect(status().isNoContent());
    mvc.perform(admin(delete(memberPath))).andExpect(status().isNoContent());
    mvc.perform(member(get("/api/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0]").doesNotExist());
    mvc.perform(member(get(productWorkspace + "/tree"))).andExpect(status().isNotFound());
    mvc.perform(admin(get("/api/admin/workspaces")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(workspaceId.toString()));
  }

  private MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
    return authenticated(request, adminCookie);
  }

  private MockHttpServletRequestBuilder member(MockHttpServletRequestBuilder request) {
    return authenticated(request, memberCookie);
  }

  private MockHttpServletRequestBuilder authenticated(
      MockHttpServletRequestBuilder request, Cookie cookie) {
    return request.cookie(cookie).header("Origin", ORIGIN);
  }

  private MockHttpServletRequestBuilder write(
      MockHttpServletRequestBuilder request, String key, String body) {
    return admin(request)
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content(body);
  }

  private MockHttpServletRequestBuilder write(MockHttpServletRequestBuilder request, String body) {
    return admin(request).contentType("application/json").content(body);
  }

  private static Cookie cookie(String token) {
    return new Cookie(StudioBrowserSession.COOKIE, token);
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }
}
