package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

public record ChatSpaceTreeDTO(String treeVersion, List<Group> groups, List<Item> items) {
  public record Group(UUID id, @Nullable UUID parentId, String name, int position) {}

  public record Branch(UUID id, String title) {}

  public record Item(
      UUID id,
      @Nullable UUID groupId,
      int position,
      String kind,
      @Nullable UUID harnessSessionId,
      @Nullable UUID canvasId,
      @Nullable String canvasTitle,
      @Nullable String sessionTitle,
      @Nullable List<Branch> branches,
      @Nullable UUID environmentId,
      @Nullable String cwd,
      UUID createdByUserId) {}
}
