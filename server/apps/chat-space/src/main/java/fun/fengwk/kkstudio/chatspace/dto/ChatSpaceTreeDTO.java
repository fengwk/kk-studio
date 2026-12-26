package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

public record ChatSpaceTreeDTO(String treeVersion, List<Group> groups, List<Session> sessions) {
  public record Group(UUID id, @Nullable UUID parentId, String name, int position) {}

  public record Branch(UUID id, String title) {}

  public record Session(
      UUID id,
      @Nullable UUID groupId,
      int position,
      String title,
      List<Branch> branches,
      UUID environmentId,
      String cwd,
      UUID createdByUserId) {}
}
