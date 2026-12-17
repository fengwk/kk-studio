package fun.fengwk.kkstudio.chatspace;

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
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.Optional;
import java.util.UUID;

class SessionCwdProbeTest {

  private static final EnvironmentId ENVIRONMENT_ID =
      EnvironmentId.of(UUID.fromString("e30755ec-6f20-4a31-8a30-20d2c0304c5a"));
  private static final HostStamp STAMP =
      new HostStamp(ENVIRONMENT_ID, UUID.fromString("11111111-1111-1111-1111-111111111111"));
  private static final String CWD = "/host/work space";

  @Test
  void validProbeReturnsTheHostEvidenceUsedForDirectoryValidation() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    when(queries.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE)).thenReturn(true);
    String windowsCwd = "C:\\work\\space";
    when(queries.directory(STAMP, windowsCwd, DirectoryUse.SESSION_CREATE)).thenReturn(true);

    SessionCwdProbe probe = new SessionCwdProbe(queries);
    assertEquals(STAMP, probe.probe(ENVIRONMENT_ID, CWD));
    assertEquals(STAMP, probe.probe(ENVIRONMENT_ID, windowsCwd));
    verify(queries).directory(STAMP, CWD, DirectoryUse.SESSION_CREATE);
    verify(queries).directory(STAMP, windowsCwd, DirectoryUse.SESSION_CREATE);
  }

  @Test
  void rejectsNonabsolutePathBeforeResolvingAHost() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    SessionCwdProbe probe = new SessionCwdProbe(queries);

    assertThrows(DomainException.class, () -> probe.probe(ENVIRONMENT_ID, null));
    assertThrows(DomainException.class, () -> probe.probe(ENVIRONMENT_ID, "relative/path"));
    assertThrows(DomainException.class, () -> probe.probe(ENVIRONMENT_ID, "C:relative"));
    verifyNoInteractions(queries);
  }

  @Test
  void rejectsAPathThatIsNotAnExistingDirectory() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);
    when(queries.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    when(queries.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE)).thenReturn(false);

    assertThrows(
        DomainException.class, () -> new SessionCwdProbe(queries).probe(ENVIRONMENT_ID, CWD));
  }

  @Test
  void distinguishesOfflineHostAndSanitizesHostProbeFailures() {
    EnvironmentHostQueries offline = mock(EnvironmentHostQueries.class);
    when(offline.ready(ENVIRONMENT_ID)).thenReturn(Optional.empty());
    DomainException unavailable =
        assertThrows(
            DomainException.class, () -> new SessionCwdProbe(offline).probe(ENVIRONMENT_ID, CWD));
    assertEquals("ENVIRONMENT_OFFLINE", unavailable.reason());

    EnvironmentHostQueries failed = mock(EnvironmentHostQueries.class);
    when(failed.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    when(failed.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE))
        .thenThrow(DomainException.unavailable("HOST_CWD_PROBE_FAILED", "private host diagnostic"));
    DomainException failure =
        assertThrows(
            DomainException.class, () -> new SessionCwdProbe(failed).probe(ENVIRONMENT_ID, CWD));
    assertEquals("CWD_PROBE_FAILED", failure.reason());
    assertEquals("Could not check the working directory", failure.getMessage());
  }

  @Test
  void requireCurrentDelegatesTheStampFence() {
    EnvironmentHostQueries queries = mock(EnvironmentHostQueries.class);

    new SessionCwdProbe(queries).requireCurrent(STAMP);

    verify(queries).requireCurrent(STAMP);
  }
}
