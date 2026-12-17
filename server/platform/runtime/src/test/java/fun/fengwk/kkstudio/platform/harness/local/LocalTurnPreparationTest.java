package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;

import java.util.UUID;

class LocalTurnPreparationTest {

  private static final HostStamp STAMP =
      new HostStamp(
          EnvironmentId.of(UUID.fromString("11111111-1111-1111-1111-111111111111")),
          UUID.fromString("22222222-2222-2222-2222-222222222222"));

  @Test
  void returnsAvailableRuntimeEvidenceFromTheStampedHost() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    var available = new RuntimeProbe.Available("22.1.0", true, true, true, "turn");
    when(queries.runtime(STAMP, "node")).thenReturn(available);

    RuntimeProbe.Available result = new LocalTurnPreparation(queries).probe(STAMP, "node");

    assertEquals(available, result);
    verify(queries).runtime(STAMP, "node");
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
