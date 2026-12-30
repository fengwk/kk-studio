package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 云端通知子任务的只读批量展示投影；waitingJobs 仅对有后台工作的子线程按同事务活动判定计算。 */
public final class SubagentJobs {
  private SubagentJobs() {}

  public static List<JobView> read(
      HarnessStore.Transaction tx, ThreadState parent, DriverRegistry drivers) {
    var joins = tx.joins().loadIncompleteChildren(parent.id());
    if (joins.isEmpty()) {
      return List.of();
    }
    var facts =
        tx.joins().loadChildJobFacts(parent.id()).stream()
            .collect(Collectors.toMap(ChildJobFacts::childThreadId, Function.identity()));
    Map<Long, Integer> backgroundByChild = new LinkedHashMap<>();
    for (var join : joins) {
      var fact = facts.get(join.childThreadId());
      int background = fact.childJoins() + fact.shellJobs();
      if (background > 0) {
        backgroundByChild.put(join.childThreadId(), background);
      }
    }
    Map<Long, ThreadRuntimeStatus> childStatuses = new HashMap<>();
    if (!backgroundByChild.isEmpty()) {
      List<ThreadState> children = tx.threads().findAll(backgroundByChild.keySet());
      List<ThreadRuntimeStatus> statuses = ExecutionActivity.readStatuses(tx, children, drivers);
      for (int i = 0; i < children.size(); i++) {
        childStatuses.put(children.get(i).id(), statuses.get(i));
      }
    }
    return joins.stream()
        .map(
            join -> {
              var fact = facts.get(join.childThreadId());
              int backgroundTasks = backgroundByChild.getOrDefault(join.childThreadId(), 0);
              Integer waitingJobs =
                  backgroundTasks > 0
                          && childStatuses.get(join.childThreadId()) == ThreadRuntimeStatus.WAITING
                      ? backgroundTasks
                      : null;
              return new JobView(
                  join.invocationId().toString(),
                  JobKind.SUBAGENT,
                  fact.stopped() ? JobStatus.STOPPING : JobStatus.RUNNING,
                  join.title(),
                  join.toolCallId(),
                  null,
                  activity(fact),
                  waitingJobs,
                  fact.turns(),
                  fact.toolCalls(),
                  join.childThreadId(),
                  join.createdAt(),
                  null,
                  null,
                  !fact.stopped(),
                  JobSource.KK);
            })
        .toList();
  }

  private static String activity(ChildJobFacts fact) {
    if (fact.toolName() == null) {
      return null;
    }
    String value = fact.toolName();
    var input = HarnessJson.STRICT.readTree(fact.argumentsJson());
    for (String key : List.of("path", "pattern", "command", "title", "query")) {
      var field = input.get(key);
      if (field != null && field.isString()) {
        value += ": " + field.asString();
        break;
      }
    }
    value = value.replaceAll("(?U)\\s+", " ").strip();
    return JobTitles.truncate(value);
  }
}
