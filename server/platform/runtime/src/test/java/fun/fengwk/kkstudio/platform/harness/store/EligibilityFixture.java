package fun.fengwk.kkstudio.platform.harness.store;

import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class EligibilityFixture {
  private EligibilityFixture() {}

  public static SpaceAccess access(JdbcClient client, AgentAccessQuery agents) {
    return access(client, agents, Map.of());
  }

  static SpaceAccess access(
      JdbcClient client, AgentAccessQuery agents, Map<UUID, Long> epochsBySubject) {
    var relations = mock(SpaceRelations.class);
    when(relations.grantEpochs(anySet()))
        .thenAnswer(
            invocation -> {
              Set<SpaceRelations.GrantKey> keys = invocation.getArgument(0);
              var epochs = new LinkedHashMap<SpaceRelations.GrantKey, Long>();
              keys.forEach(key -> epochs.put(key, epochsBySubject.getOrDefault(key.subject(), 0L)));
              return epochs;
            });

    return new SpaceAccess(
        relations, new StudioUserLock(client), client, new EnvironmentAccessQuery(client), agents);
  }

  static AgentAccessQuery builtinAgents(UUID agentOwner) {
    var agents = mock(AgentAccessQuery.class);
    when(agents.activeOwners(anyCollection()))
        .thenAnswer(
            invocation -> {
              Collection<UUID> ids = invocation.getArgument(0);
              return ids.stream().collect(Collectors.toMap(id -> id, id -> agentOwner));
            });
    return agents;
  }
}
