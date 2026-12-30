package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.util.UUID;

/** Verifies the directory event projection against the PostgreSQL-backed HTTP tree. */
class ChatSpaceTreeProjectionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String BASE = "/api/chat-spaces";
  private static final String ORIGIN = "http://localhost";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;
  @Autowired private ChatSpaceTreeEventPublisher publisher;

  private MockMvc mvc;
  private Cookie actorCookie;
  private StudioPrincipal actor;

  @BeforeEach
  void setUpActor() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    String username = "tree-projection-actor";
    accounts.create(username, "password-123", StudioRole.USER);
    String token = accounts.login(username, "password-123").token();
    actorCookie = new Cookie(StudioBrowserSession.COOKIE, token);
    actor = accounts.authenticate(token).orElseThrow();
  }

  @Test
  void projectsTheCurrentDirectoryAndDiffsById() throws Exception {
    JsonNode createdSpace =
        requestJson(
            post(BASE)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Tree projection space\"}"));
    UUID spaceId = UUID.fromString(createdSpace.get("id").asText());
    String treePath = BASE + "/" + spaceId + "/tree";
    JsonNode httpBaseline = requestJson(get(treePath).cookie(actorCookie));
    var baseline = publisher.project(actor.userId(), spaceId);
    assertEquals(httpBaseline.get("groups").size(), baseline.groups().size());

    JsonNode createdGroup =
        requestJson(
            post(BASE + "/" + spaceId + "/groups")
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"parentId\":null,\"name\":\"Resumed group\",\"expectedTreeVersion\":\""
                        + httpBaseline.get("treeVersion").asText()
                        + "\"}"));
    JsonNode currentHttpTree = requestJson(get(treePath).cookie(actorCookie));
    var current = publisher.project(actor.userId(), spaceId);
    var delta = ChatSpaceTreeEventPublisher.diff(baseline, current);
    assertEquals(currentHttpTree.get("groups").size(), current.groups().size());
    assertEquals(1, delta.groups().size());
    assertEquals(createdGroup.get("id").asText(), delta.groups().getFirst().id().toString());
    assertTrue(delta.removedGroupIds().isEmpty());
  }

  private JsonNode requestJson(MockHttpServletRequestBuilder request) throws Exception {
    String body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return mapper.readTree(body);
  }
}
