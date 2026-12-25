package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Single derivation of the tools an Agent turn may use, shared by planning and execution checks.
 */
public final class AgentTools {

  public static final String JOB_LIST = "job_list";
  public static final String JOB_CANCEL = "job_cancel";

  private AgentTools() {}

  /** Configured tools that remain usable for the current subagent availability. */
  public static List<String> configured(List<String> configuredTools, boolean hasSubagents) {
    List<String> result = new ArrayList<>(configuredTools.size());
    for (String tool : configuredTools) {
      if (BuiltinTools.TASK.equals(tool) && !hasSubagents) {
        continue;
      }
      result.add(tool);
    }
    return result;
  }

  /** Configured tools plus the job tools derived from task or shell. */
  public static List<String> withDerived(List<String> configuredTools, boolean hasSubagents) {
    LinkedHashSet<String> names = new LinkedHashSet<>();
    for (String tool : configured(configuredTools, hasSubagents)) {
      names.add(tool);
    }
    if (names.contains(BuiltinTools.TASK) || names.contains(BuiltinTools.SHELL)) {
      names.add(JOB_LIST);
      names.add(JOB_CANCEL);
    }
    return List.copyOf(names);
  }
}
