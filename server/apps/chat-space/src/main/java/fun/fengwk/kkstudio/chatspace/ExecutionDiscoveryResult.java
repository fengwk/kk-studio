package fun.fengwk.kkstudio.chatspace;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Kind;

import java.util.List;
import java.util.Map;

final class ExecutionDiscoveryResult {
  private ExecutionDiscoveryResult() {}

  record Collections(List<String> collections) {}

  record User(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String username) {}

  record Account(User user) {}

  record Page(
      List<Item> items,
      @JsonInclude(Include.ALWAYS) @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Nullable Long nextFrom,
      boolean budgetLimited) {}

  record Named(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String name) {}

  record Show(Space space, Workspace workspace) {}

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
      @Nullable Long childSessionCount) {}
}
