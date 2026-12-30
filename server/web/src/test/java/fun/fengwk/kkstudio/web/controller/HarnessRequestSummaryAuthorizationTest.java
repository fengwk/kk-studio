package fun.fengwk.kkstudio.web.controller;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.sql.Connection;
import java.util.List;

/** HTTP 前置准入和独立查询的快照内复核都必须生效。 */
@AutoConfigureMockMvc
class HarnessRequestSummaryAuthorizationTest extends WebPostgresTestSupport {
  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService spaces;
  @Autowired private StudioAccountService accounts;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @MockitoSpyBean private RequestSummaryService service;
  @MockitoSpyBean private HarnessVisibility visibility;

  @Test
  void deniedThreadDoesNotReachRequestSummaryService() throws Exception {
    Long thread = nextId();
    mvc.perform(get("/api/harness/builtin/threads/{threadId}/request-summary", thread))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.reason").value("RESOURCE_NOT_FOUND"));
    verify(visibility).requireThread(admin(), thread);
    verifyNoInteractions(service);
  }

  @Test
  void historicalOwnerNeedsCurrentMembershipInsideBothReadSnapshots() {
    var principal = admin();
    Long owner = accounts.create("summary-owner", "summary-fixture", StudioRole.USER).id();
    Long space = spaces.create(owner, "Request summaries").id();
    Long session = nextId();
    Long thread = nextId();
    Long answer = seedTurn(owner, space, session, thread, principal.userId());

    Answer<Object> checkSnapshot =
        call -> {
          assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
          assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
          assertEquals(
              Connection.TRANSACTION_REPEATABLE_READ,
              TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
          return call.callRealMethod();
        };
    doAnswer(checkSnapshot).when(visibility).requireThread(principal, thread);
    doAnswer(checkSnapshot).when(visibility).requireSession(principal, session);

    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class, () -> service.getThreadRequestSummary(principal, thread))
            .reason());
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class, () -> service.previewHistorical(principal, session, answer))
            .reason());

    spaces.putMember(owner, space, principal.userId(), Role.MEMBER);
    assertEquals(2, service.getThreadRequestSummary(principal, thread).getMessages().size());
    var preview = service.previewHistorical(principal, session, answer);
    assertEquals(1, preview.getMessages().size());
    assertEquals(AgentMessageRole.USER, preview.getMessages().getFirst().getRole());
  }

  private StudioPrincipal admin() {
    return new StudioPrincipal(WebAccountTestFixture.adminUserId(jdbc), StudioRole.ADMIN);
  }

  private Long seedTurn(Long owner, Long space, Long session, Long thread, Long agentOwner) {
    Long environment = nextId();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, 'summary', '{}'::jsonb)",
        environment,
        owner);
    var settings = HarnessRuntimeTestFixtures.settings();
    runtime.createSession(
        session,
        thread,
        "Summary",
        settings,
        null,
        placed ->
            jdbc.update(
                """
            insert into chat_space_session (workspace_mode, group_id, space_id, session_id,
                position, environment_id, cwd, created_by_user_id)
            select 'EXISTING', id, space_id, ?, 0, ?, '/workspace', ?
            from chat_space_group where space_id = ? and kind = 'ROOT'
            """,
                placed,
                environment,
                owner,
                space),
        AcceptancePreflight.IDENTITY);
    return store.transaction(
        tx -> {
          var state = tx.threads().lock(thread).orElseThrow();
          var identity =
              new TurnIdentity(
                  tx.nextId(),
                  owner,
                  space,
                  new TurnIdentity.AgentRef(settings.agentId(), agentOwner, "builtin"),
                  new TurnIdentity.Placement(environment, owner, "/workspace"),
                  List.of(),
                  tx.freezeAuthorizationEpoch());
          var now = tx.now();
          Long start = tx.nextId();
          Long user = tx.nextId();
          Long answer = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      session,
                      state.headEntryId(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, thread, identity),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      session,
                      start,
                      HarnessRuntimeTestFixtures.userMessageEntry().payload(),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      answer,
                      session,
                      user,
                      HarnessRuntimeTestFixtures.plainAssistantEntry().payload(),
                      now));
          tx.threads().update(state.advanceHead(answer, now));
          return answer;
        });
  }
}
