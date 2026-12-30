package fun.fengwk.kkstudio.studio;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.List;

@Service
public class ChatSpaceShares {
  private final JdbcClient jdbc;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;

  public ChatSpaceShares(JdbcClient jdbc, ChatSpaceService spaces, SpaceRelations relations) {
    this.jdbc = jdbc;
    this.spaces = spaces;
    this.relations = relations;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Long> sharedEnvironments(Long actor, Long space) {
    spaces.requireMember(actor, space);
    return jdbc.sql(
            "select environment_id from space_environment where space_id = :space order by environment_id")
        .param("space", space)
        .query(Long.class)
        .list();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Long> sharedAgents(Long actor, Long space) {
    spaces.requireMember(actor, space);
    return relations.sharedAgentIdsInSpace(space);
  }
}
