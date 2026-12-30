package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;

final class ChatSpaceGroups {
  private ChatSpaceGroups() {}

  static Long root(JdbcClient jdbc, Long space) {
    return system(jdbc, space, "ROOT");
  }

  static Long trash(JdbcClient jdbc, Long space) {
    return system(jdbc, space, "TRASH");
  }

  private static Long system(JdbcClient jdbc, Long space, String kind) {
    return jdbc.sql("select id from chat_space_group where space_id = :space and kind = :kind")
        .param("space", space)
        .param("kind", kind)
        .query(Long.class)
        .single();
  }

  static Long resolve(JdbcClient jdbc, Long space, @Nullable Long group) {
    if (group == null) {
      return root(jdbc, space);
    }
    if (group <= 0) {
      throw DomainException.validation("groupId", "Expected a positive group ID");
    }
    return jdbc.sql(
            "select id from chat_space_group where space_id = :space and id = :id and kind = 'NORMAL'")
        .param("space", space)
        .param("id", group)
        .query(Long.class)
        .optional()
        .orElseThrow(
            () ->
                DomainException.notFound(
                    "chat-space-group", "RESOURCE_NOT_FOUND", "Group does not exist"));
  }
}
