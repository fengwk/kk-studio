package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;

final class ChatSpaceGroups {
  private ChatSpaceGroups() {}

  static @Nullable Long resolve(JdbcClient jdbc, Long space, @Nullable Long group) {
    if (group == null) {
      return null;
    }
    if (group <= 0) {
      throw DomainException.validation("groupId", "Expected a positive group ID");
    }
    return jdbc.sql("select id from space_folder where space_id = :space and id = :id")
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
