package fun.fengwk.kkstudio.platform.harness.access;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;

import java.util.Optional;
import java.util.UUID;

class SpaceAccessTest {
  @Test
  void evenPersonalEnvironmentUploadsRequireActiveMembershipAndAvailableAsset() {
    UUID actor = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    var relations = mock(SpaceRelations.class);
    var environments = mock(EnvironmentAccessQuery.class);
    var jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var access = new SpaceAccess(relations, null, jdbc, environments, null);
    when(jdbc.sql(anyString()).param("id", actor).query(Boolean.class).optional())
        .thenReturn(Optional.of(true));
    when(environments.find(environment))
        .thenReturn(Optional.of(new AssetAccessState(actor, false, true)));
    when(relations.isActive(space)).thenReturn(true);
    assertFalse(access.canUploadTemp(actor, environment, space));
    when(relations.membership(space, actor)).thenReturn(Optional.of(Role.MEMBER));
    assertTrue(access.canUploadTemp(actor, environment, space));
    when(relations.isActive(space)).thenReturn(false);
    assertFalse(access.canUploadTemp(actor, environment, space));
    assertTrue(access.canUseEnv(actor, environment, space));
    when(relations.isActive(space)).thenReturn(true);
    when(environments.find(environment))
        .thenReturn(Optional.of(new AssetAccessState(actor, true, true)));
    assertFalse(access.canUploadTemp(actor, environment, space));
  }
}
