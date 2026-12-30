package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.UUID;

final class ChatSpaceGroups {
  private ChatSpaceGroups() {}

  static UUID root(JdbcClient jdbc, UUID space) {
    return system(jdbc, space, "ROOT");
  }

  static UUID trash(JdbcClient jdbc, UUID space) {
    return system(jdbc, space, "TRASH");
  }

  private static UUID system(JdbcClient jdbc, UUID space, String kind) {
    return jdbc.sql("select id from chat_space_group where space_id = :space and kind = :kind")
        .param("space", space)
        .param("kind", kind)
        .query(UUID.class)
        .single();
  }

  static UUID resolve(JdbcClient jdbc, UUID space, @Nullable UUID group) {
    if (group == null) {
      return root(jdbc, space);
    }
    return jdbc.sql(
            "select id from chat_space_group where space_id = :space and id = :id and kind = 'NORMAL'")
        .param("space", space)
        .param("id", group)
        .query(UUID.class)
        .optional()
        .orElseThrow(
            () ->
                DomainException.notFound(
                    "chat-space-group", "RESOURCE_NOT_FOUND", "Group does not exist"));
  }
}
