package fun.fengwk.kkstudio.platform.harness.task;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime.SubagentRuntime;

import java.util.ArrayList;
import java.util.List;

/**
 * Single derivation of the tools an Agent turn may use, shared by planning and execution checks.
 */
public final class AgentTools {

  private AgentTools() {}

  /** A subagent bound to an Environment is usable only by turns placed in that Environment. */
  public static boolean eligibleSubagent(SubagentRuntime subagent, @Nullable Placement placement) {
    return subagent.environmentId() == null
        || (placement != null && subagent.environmentId().equals(placement.environmentId()));
  }

  /** Configured tools plus the job tools derived from task or shell. */
  public static List<String> withDerived(List<String> configuredTools, boolean hasSubagents) {
    List<String> result = new ArrayList<>(configuredTools.size());
    for (String tool : configuredTools) {
      if (BuiltinTools.TASK.equals(tool) && !hasSubagents) {
        continue;
      }
      result.add(tool);
    }
    if (result.contains(BuiltinTools.TASK) || result.contains(BuiltinTools.SHELL)) {
      result.add(BuiltinTools.JOB_LIST);
      result.add(BuiltinTools.JOB_CANCEL);
    }
    return result;
  }
}
