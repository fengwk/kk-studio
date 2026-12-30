package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreatedDTO;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Production Local preparation opening paths. */
class LocalTurnPreparationPostgresIntegrationTest extends LocalTurnPostgresTestSupport {
  @Test
  void activeLocalAgentDeletePreservesQueuedHttpOpeningUntilArchive() throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);

    String username = "local-archive-member";
    String password = "test-password";
    Long member = accounts.create(username, password, StudioRole.USER).id();
    spaces.putMember(actor, space, member);
    jdbc.update(
        "insert into environment_share(environment_id,user_id) values (?,?)", environment, member);
    jdbc.update("insert into agent_share(agent_id,user_id) values (?,?)", agent, member);
    String cookie = StudioBrowserSession.COOKIE + "=" + accounts.login(username, password).token();
    var openRequest =
        HttpRequest.newBuilder(URI.create(origin() + "/api/chat-spaces/" + space + "/sessions"))
            .header("Origin", origin())
            .header("Cookie", cookie)
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    json.writeValueAsString(
                        new ChatSpaceSessionCreateDTO(
                            "Local opening",
                            null,
                            environment,
                            "/work",
                            WorkspaceMode.EXISTING,
                            agent,
                            List.of(new TextDTO("queued Local turn"))))))
            .build();
    HttpResponse<String> createdResponse =
        http.send(openRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, createdResponse.statusCode(), createdResponse.body());
    ChatSpaceSessionCreatedDTO created =
        json.readValue(createdResponse.body(), ChatSpaceSessionCreatedDTO.class);
    Long threadId = created.threadId();
    assertEquals(1, localClients.probeCount.get());

    var replay = http.send(openRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, replay.statusCode(), replay.body());
    assertEquals(created, json.readValue(replay.body(), ChatSpaceSessionCreatedDTO.class));
    assertEquals(1, localClients.probeCount.get(), "replay must not probe the Local host again");
    assertEquals(
        actor,
        jdbc.queryForObject(
            "select a.agent_owner_id from harness_thread_command c"
                + " join harness_control_authorization a on a.control_id = cast(c.payload ->> 'identity' as bigint)"
                + " where c.thread_id = ? and c.kind = 'USER_MESSAGE'",
            Long.class,
            threadId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));

    long agentVersion =
        jdbc.queryForObject("select version from agent where id = ?", Long.class, agent);
    var deleteRequest =
        HttpRequest.newBuilder(
                URI.create(
                    origin()
                        + "/api/platform/agents/"
                        + agent
                        + "?expectedVersion="
                        + agentVersion))
            .header("Origin", origin())
            .header("Cookie", adminCookieHeader())
            .DELETE()
            .build();
    HttpResponse<String> deleteResponse =
        http.send(deleteRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(204, deleteResponse.statusCode(), deleteResponse.body());
    awaitThreadWorkCleared(threadId);
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from agent_share where agent_id = ?", Integer.class, agent));
  }
}
