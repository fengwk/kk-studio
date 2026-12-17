package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.Optional;
import java.util.UUID;

class SessionDirectoryProbeTest {

  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final HostStamp STAMP =
      new HostStamp(
          EnvironmentId.of(ENVIRONMENT_ID),
          UUID.fromString("22222222-2222-2222-2222-222222222222"));
  private static final String CWD = "/srv/project";

  @Test
  void returnsTheHostStampThatValidatedTheForkDirectory() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(queries.directory(STAMP, CWD, DirectoryUse.FORK)).thenReturn(true);

    HostStamp result = new SessionDirectoryProbe(queries).requireDirectory(ENVIRONMENT_ID, CWD);

    assertEquals(STAMP, result);
    verify(queries).directory(STAMP, CWD, DirectoryUse.FORK);
  }

  @Test
  void rejectsAPathThatIsNotAnExistingReadableDirectory() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.ready(STAMP.environmentId())).thenReturn(Optional.of(STAMP));
    when(queries.directory(STAMP, CWD, DirectoryUse.FORK)).thenReturn(false);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> new SessionDirectoryProbe(queries).requireDirectory(ENVIRONMENT_ID, CWD));

    assertEquals(DomainErrorCode.VALIDATION, failure.code());
  }

  @Test
  void rejectsAnEnvironmentWithoutAReadyRoute() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.ready(STAMP.environmentId())).thenReturn(Optional.empty());

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> new SessionDirectoryProbe(queries).requireDirectory(ENVIRONMENT_ID, CWD));

    assertEquals(DomainErrorCode.IN_USE, failure.code());
  }

  @Test
  void requireCurrentDelegatesTheStampFence() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);

    new SessionDirectoryProbe(queries).requireCurrent(STAMP);

    verify(queries).requireCurrent(STAMP);
  }
}
