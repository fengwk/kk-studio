package fun.fengwk.kkstudio.platform.harness.builtin.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.query.BuiltinRequestQuery;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseTurnResolver;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

class ModelRequestDebugServiceTest {

  private static final Instant NOW = Instant.parse("2026-08-17T00:00:00Z");

  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final DatabaseTurnResolver turnResolver = mock(DatabaseTurnResolver.class);
  private final AgentRepository agents = mock(AgentRepository.class);
  private final BuiltinRequestQuery requests = mock(BuiltinRequestQuery.class);
  private final ModelRequestDebugService service =
      new ModelRequestDebugService(
          runtime,
          turnResolver,
          agents,
          new AgentConfigCodec(JsonMapper.builder().build()),
          requests,
          Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void returnsOnlyNonSensitiveProjectionWithoutActor() {
    UUID threadId = UUID.randomUUID();
    HarnessModelRequestDebugDTO projection =
        service.getModelRequestDebug(
            threadId, new ModelSelection("model", "variant"), "environment");

    assertNotNull(projection);
    assertEquals(HarnessModelRequestDebugDTO.Kind.NEXT_REQUEST_PREVIEW, projection.getKind());
    assertEquals(NOW, projection.getGeneratedAt());
    assertEquals("model", projection.getModel().getModelName());
    assertEquals("variant", projection.getModel().getVariant());
    assertEquals("environment", projection.getEnvironmentName());
    assertEquals("", projection.getSystemInstruction());
    assertEquals("ACTOR_REQUIRED", projection.getPlanningError());
    assertNotNull(projection.getTools());
    assertEquals(0, projection.getTools().size());
    assertNotNull(projection.getSubagents());
    assertEquals(0, projection.getSubagents().size());
    assertNull(projection.getFrozenInvocation());
    assertNull(projection.getCacheControl());
    verifyNoInteractions(runtime, turnResolver, agents, requests);
  }
}
