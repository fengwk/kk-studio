package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceDirectoryBrowserTest {
  private static final Long ACTOR = 11L;
  private static final Long SPACE = 22L;
  private static final Long ENVIRONMENT = 33L;
  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.of(ENVIRONMENT);
  private static final HostStamp STAMP =
      new HostStamp(ENVIRONMENT_ID, UUID.fromString("11111111-1111-1111-1111-111111111111"));
  private static final HostDirectoryQuery QUERY = new HostDirectoryQuery("/work", null);
  private static final HostDirectoryPage PAGE =
      new HostDirectoryPage("/work", "/", List.of("/"), List.of("child"), false);

  @Test
  void rejectsBeforeHostRoundTripWhenActorCannotUseEnvironment() {
    SpaceAccess access = mock(SpaceAccess.class);
    EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(false);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () ->
                new ChatSpaceDirectoryBrowser(access, hosts)
                    .directories(ACTOR, SPACE, ENVIRONMENT, QUERY));

    assertEquals("environment", failure.resource());
    verify(access).canUseEnv(ACTOR, ENVIRONMENT, SPACE);
    verifyNoInteractions(hosts);
  }

  @Test
  void rechecksAuthorizationAfterHostRoundTripAndHidesRevokedEnvironment() {
    SpaceAccess access = mock(SpaceAccess.class);
    EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true, false);
    when(hosts.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    when(hosts.directories(STAMP, QUERY)).thenReturn(PAGE);

    assertThrows(
        DomainException.class,
        () ->
            new ChatSpaceDirectoryBrowser(access, hosts)
                .directories(ACTOR, SPACE, ENVIRONMENT, QUERY));

    verify(access, times(2)).canUseEnv(ACTOR, ENVIRONMENT, SPACE);
    verify(hosts).ready(ENVIRONMENT_ID);
    verify(hosts).directories(STAMP, QUERY);
  }

  @Test
  void returnsHostPageAfterBothAuthorizationChecks() {
    SpaceAccess access = mock(SpaceAccess.class);
    EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true);
    when(hosts.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    when(hosts.directories(STAMP, QUERY)).thenReturn(PAGE);

    assertSame(
        PAGE,
        new ChatSpaceDirectoryBrowser(access, hosts).directories(ACTOR, SPACE, ENVIRONMENT, QUERY));

    verify(access, times(2)).canUseEnv(ACTOR, ENVIRONMENT, SPACE);
    verify(hosts).ready(ENVIRONMENT_ID);
    verify(hosts).directories(STAMP, QUERY);
  }

  @Test
  void reportsOfflineWithoutBrowsingAndDoesNotRetry() {
    SpaceAccess access = mock(SpaceAccess.class);
    EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true);
    when(hosts.ready(ENVIRONMENT_ID)).thenReturn(Optional.empty());

    DomainException failure =
        assertThrows(
            DomainException.class,
            () ->
                new ChatSpaceDirectoryBrowser(access, hosts)
                    .directories(ACTOR, SPACE, ENVIRONMENT, QUERY));

    assertEquals("ENVIRONMENT_OFFLINE", failure.reason());
    verify(access).canUseEnv(ACTOR, ENVIRONMENT, SPACE);
    verify(hosts).ready(ENVIRONMENT_ID);
    verify(hosts, never()).directories(any(), any());
  }

  @Test
  void propagatesHostFailureWithoutRepeatingHostCallsOrAuthorization() {
    SpaceAccess access = mock(SpaceAccess.class);
    EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
    when(access.canUseEnv(ACTOR, ENVIRONMENT, SPACE)).thenReturn(true);
    when(hosts.ready(ENVIRONMENT_ID)).thenReturn(Optional.of(STAMP));
    DomainException failure =
        DomainException.unavailable("HOST_DIRECTORY_FAILED", "Host directory query failed");
    when(hosts.directories(STAMP, QUERY)).thenThrow(failure);

    assertSame(
        failure,
        assertThrows(
            DomainException.class,
            () ->
                new ChatSpaceDirectoryBrowser(access, hosts)
                    .directories(ACTOR, SPACE, ENVIRONMENT, QUERY)));

    verify(access).canUseEnv(ACTOR, ENVIRONMENT, SPACE);
    verify(hosts).ready(ENVIRONMENT_ID);
    verify(hosts).directories(STAMP, QUERY);
  }
}
