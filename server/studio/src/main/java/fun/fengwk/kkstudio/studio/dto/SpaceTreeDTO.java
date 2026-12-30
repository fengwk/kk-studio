package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;

public record SpaceTreeDTO(List<Folder> folders, List<Session> sessions) {
  public record Folder(Long id, @Nullable Long parentId, String name, int position) {}

  public record Thread(Long id, String title, String cwd, Long headEntryId, boolean canCompare) {}

  public record Session(
      Long id,
      @Nullable Long folderId,
      int position,
      String title,
      List<Thread> threads,
      Long environmentId,
      WorkspaceMode workspaceMode,
      @Nullable String cwd,
      Long createdByUserId) {}
}
