package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** Verifies directory cursor resume against the real HTTP tree and PostgreSQL projection. */
class ChatSpaceTreeCursorPostgresIntegrationTest extends WebPostgresTestSupport {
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
    String username = "tree-cursor-actor";
    accounts.create(username, "password-123", StudioRole.USER);
    String token = accounts.login(username, "password-123").token();
    actorCookie = new Cookie(StudioBrowserSession.COOKIE, token);
    actor = accounts.authenticate(token).orElseThrow();
  }

  @Test
  void resumesFromTheHttpTreeCursorAndResyncsAnUnknownGap() throws Exception {
    JsonNode createdSpace =
        requestJson(
            post(BASE)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Tree cursor space\"}"));
    UUID spaceId = UUID.fromString(createdSpace.get("id").asText());
    String treePath = BASE + "/" + spaceId + "/tree";
    JsonNode httpBaseline = requestJson(get(treePath).cookie(actorCookie));
    ChatSpaceTreeEventPublisher.Initial baseline =
        publisher.initialize(actor.userId(), spaceId, null);
    assertEquals(httpBaseline.get("treeVersion").asText(), baseline.current().treeVersion());

    JsonNode createdGroup =
        requestJson(
            post(BASE + "/" + spaceId + "/groups")
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"parentId\":null,\"name\":\"Resumed group\",\"expectedTreeVersion\":\""
                        + baseline.current().treeVersion()
                        + "\"}"));
    JsonNode currentHttpTree = requestJson(get(treePath).cookie(actorCookie));
    ChatSpaceTreeEventPublisher.Initial resumed =
        publisher.initialize(actor.userId(), spaceId, baseline.current().treeVersion());

    assertFalse(resumed.resync());
    assertEquals(currentHttpTree.get("treeVersion").asText(), resumed.delta().cursor());
    assertEquals(baseline.current().treeVersion(), resumed.delta().fromCursor());
    assertTrue(
        resumed.delta().groups().stream()
            .anyMatch(group -> group.id().toString().equals(createdGroup.get("id").asText())));

    ChatSpaceTreeEventPublisher.Initial gap =
        publisher.initialize(actor.userId(), spaceId, "999999");
    assertTrue(gap.resync());
    assertEquals(currentHttpTree.get("treeVersion").asText(), gap.current().treeVersion());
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
