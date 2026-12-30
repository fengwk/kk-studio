package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.List;
import java.util.UUID;

class LocalTurnPreparationTest {

  private static final HostStamp STAMP =
      new HostStamp(
          EnvironmentId.of(Long.valueOf(1118481L)),
          UUID.fromString("22222222-2222-2222-2222-222222222222"));

  @Test
  void returnsAvailableRuntimeEvidenceFromTheStampedHost() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    var available = new RuntimeProbe.Available("22.1.0", true, true, true, true, "turn");
    when(queries.runtime(STAMP, "node")).thenReturn(available);

    RuntimeProbe.Available result = new LocalTurnPreparation(queries).probe(STAMP, "node");

    assertEquals(available, result);
    verify(queries).runtime(STAMP, "node");
  }

  @Test
  void readsSelectedSkillsAndSkipsTheHostOnlyWhenNothingIsRequested() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    var preparation = new LocalTurnPreparation(queries);
    assertEquals(List.of(), preparation.skills(STAMP, "/work", List.of(), false));
    verifyNoInteractions(queries);

    Long skillId = nextTestId();
    var skill = new HostAgentContext.Skill("review", "Review changes", "/skills/review/SKILL.md");
    when(queries.agentContext(STAMP, "/work", List.of(skillId), List.of(), true, false))
        .thenReturn(new HostAgentContext(List.of(skill), List.of()));
    assertEquals(List.of(skill), preparation.skills(STAMP, "/work", List.of(skillId), false));

    var project = new HostAgentContext.Skill("deploy", "Deploy", "/work/.agents/skills/d/SKILL.md");
    when(queries.agentContext(STAMP, "/work", List.of(), List.of(), true, true))
        .thenReturn(new HostAgentContext(List.of(project), List.of()));
    assertEquals(List.of(project), preparation.skills(STAMP, "/work", List.of(), true));
  }

  @Test
  void rejectsAnUnsupportedRuntime() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.runtime(STAMP, "node")).thenReturn(new RuntimeProbe.Unsupported());

    DomainException failure =
        assertThrows(
            DomainException.class, () -> new LocalTurnPreparation(queries).probe(STAMP, "node"));

    assertEquals("LOCAL_RUNTIME_UNSUPPORTED", failure.reason());
  }
}
