package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Tool execution rechecks the current Agent without resolving its model. */
class CatalogToolExecutionAuthorizationTest {

  private static final UUID AGENT_ID = UUID.randomUUID();
  private static final UUID OWNER_ID = UUID.randomUUID();
  private static final UUID ENVIRONMENT_ID = UUID.randomUUID();
  private static final UUID OTHER_ENVIRONMENT_ID = UUID.randomUUID();
  private static final TurnIdentity IDENTITY =
      new TurnIdentity(
          UUID.randomUUID(),
          OWNER_ID,
          new UUID(0L, 999L),
          new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, "builtin"),
          new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), "/work"),
          List.of(),
          UUID.randomUUID(),
          0);

  @Test
  void rechecksConfiguredAndDerivedToolsWithoutResolvingModel() {
    AgentRuntimeReader reader = mock(AgentRuntimeReader.class);
    SpaceAccess access = mock(SpaceAccess.class);
    var authorization = new CatalogToolExecutionAuthorization(access, reader);
    when(reader.readCurrentAgent(AGENT_ID, OWNER_ID))
        .thenReturn(
            runtime(
                List.of("shell", "task"),
                List.of(
                    new AgentRuntime.SubagentRuntime(
                        UUID.randomUUID(), "worker", "worker", ENVIRONMENT_ID))));

    assertEquals(Optional.empty(), authorization.check(IDENTITY, request("shell")));
    assertEquals(Optional.empty(), authorization.check(IDENTITY, request("job_list")));
    assertEquals(Optional.empty(), authorization.check(IDENTITY, request("job_cancel")));
    assertEquals(Optional.empty(), authorization.check(IDENTITY, request("task")));

    ToolInvocationError removed = authorization.check(IDENTITY, request("read")).orElseThrow();
    assertEquals("TOOL_NOT_ALLOWED", removed.kind());
    assertTrue(removed.message().contains("read"));

    when(access.revoked(IDENTITY)).thenReturn(true);
    assertEquals(
        "TOOL_NOT_ALLOWED", authorization.check(IDENTITY, request("shell")).orElseThrow().kind());
  }

  @Test
  void deniesToolRemovedOrSubagentRemovedOrAgentDeleted() {
    AgentRuntimeReader reader = mock(AgentRuntimeReader.class);
    CatalogToolExecutionAuthorization authorization =
        new CatalogToolExecutionAuthorization(mock(SpaceAccess.class), reader);

    when(reader.readCurrentAgent(AGENT_ID, OWNER_ID)).thenReturn(runtime(List.of(), List.of()));
    assertEquals(
        "TOOL_NOT_ALLOWED", authorization.check(IDENTITY, request("shell")).orElseThrow().kind());
    assertEquals(
        "TOOL_NOT_ALLOWED", authorization.check(IDENTITY, request("task")).orElseThrow().kind());

    UUID worker = UUID.randomUUID();
    when(reader.readCurrentAgent(AGENT_ID, OWNER_ID))
        .thenReturn(
            runtime(
                List.of("task"),
                List.of(
                    new AgentRuntime.SubagentRuntime(worker, "worker", "worker", ENVIRONMENT_ID))),
            runtime(
                List.of("task"),
                List.of(
                    new AgentRuntime.SubagentRuntime(
                        worker, "worker", "worker", OTHER_ENVIRONMENT_ID))));
    assertEquals(Optional.empty(), authorization.check(IDENTITY, request("job_list")));
    assertEquals(
        "TOOL_NOT_ALLOWED",
        authorization.check(IDENTITY, request("job_list")).orElseThrow().kind());
    assertEquals(
        "TOOL_NOT_ALLOWED", authorization.check(IDENTITY, request("task")).orElseThrow().kind());

    doThrow(DomainException.notFound("agent")).when(reader).readCurrentAgent(AGENT_ID, OWNER_ID);
    assertEquals(
        "TOOL_NOT_ALLOWED", authorization.check(IDENTITY, request("shell")).orElseThrow().kind());

    DomainException unexpected = DomainException.conflict("AGENT_REFERENCE_UNAVAILABLE", "broken");
    doThrow(unexpected).when(reader).readCurrentAgent(AGENT_ID, OWNER_ID);
    assertThrows(DomainException.class, () -> authorization.check(IDENTITY, request("shell")));
  }

  private static AgentRuntime runtime(
      List<String> tools, List<AgentRuntime.SubagentRuntime> subagents) {
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(OWNER_ID)
            .name("assistant")
            .config(new AgentConfig.Builtin(null, null, null, tools))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, subagents, null);
  }

  private static ToolInvocationRequest request(String toolName) {
    ToolInvocationRequest request = mock(ToolInvocationRequest.class);
    when(request.call()).thenReturn(new ToolCall("call-1", toolName, "{}"));
    return request;
  }
}
