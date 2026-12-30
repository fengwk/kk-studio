package fun.fengwk.kkstudio.chatspace;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Kind;

import java.util.List;
import java.util.Map;

sealed interface ExecutionDiscoveryResult {
  enum Rejected implements ExecutionDiscoveryResult {
    FORBIDDEN,
    UNAVAILABLE
  }

  record Collections(List<String> collections) implements ExecutionDiscoveryResult {}

  record User(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String username) {}

  record Account(User user) implements ExecutionDiscoveryResult {}

  record Matches(List<Item> items, boolean more) implements ExecutionDiscoveryResult {}

  record Named(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String name) {}

  record Show(Space space, Workspace workspace) implements ExecutionDiscoveryResult {}

  record Space(
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
      String name,
      Map<String, Window> collections,
      long ancestorsOmitted) {}

  record Workspace(String mode, String cwd, boolean cwdTruncated) {}

  record Window(List<Item> items, long earlier, long more) {}

  @JsonInclude(Include.NON_NULL)
  record Item(
      Kind type,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
      String name,
      boolean current,
      @Nullable Named parent,
      @Nullable Long threadCount,
      @Nullable String description,
      @Nullable Boolean descriptionTruncated,
      @Nullable Boolean online,
      @Nullable Window children) {}

  @JsonInclude(Include.NON_NULL)
  record Detail(
      Item item,
      @Nullable Named group,
      @Nullable Named environment,
      @Nullable String workspaceMode,
      @Nullable String driver,
      @Nullable Boolean environmentReady,
      @JsonFormat(shape = JsonFormat.Shape.STRING) @Nullable Long ownerId,
      @Nullable Boolean shared,
      @Nullable Long childGroupCount,
      @Nullable Long childSessionCount)
      implements ExecutionDiscoveryResult {}
}
