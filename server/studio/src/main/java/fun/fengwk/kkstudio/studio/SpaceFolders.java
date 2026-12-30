package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;

final class SpaceFolders {
  private SpaceFolders() {}

  static @Nullable Long resolve(JdbcClient jdbc, Long space, @Nullable Long folder) {
    if (folder == null) {
      return null;
    }
    if (folder <= 0) {
      throw DomainException.validation("folderId", "Expected a positive folder ID");
    }
    return jdbc.sql("select id from space_folder where space_id = :space and id = :id")
        .param("space", space)
        .param("id", folder)
        .query(Long.class)
        .optional()
        .orElseThrow(
            () ->
                DomainException.notFound(
                    "space-folder", "RESOURCE_NOT_FOUND", "Folder does not exist"));
  }
}
