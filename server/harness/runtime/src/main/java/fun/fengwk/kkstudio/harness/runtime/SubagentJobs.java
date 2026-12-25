package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobTitles;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 云端通知子任务的只读批量展示投影，不参与执行收敛判定。 */
public final class SubagentJobs {
  private SubagentJobs() {}

  public static List<JobView> read(HarnessStore.Transaction tx, ThreadState parent) {
    var joins = tx.joins().loadIncompleteChildren(parent.id());
    if (joins.isEmpty()) {
      return List.of();
    }
    var facts =
        tx.joins().loadChildJobFacts(parent.id()).stream()
            .collect(Collectors.toMap(ChildJobFacts::childThreadId, Function.identity()));
    return joins.stream()
        .map(
            join -> {
              var fact = facts.get(join.childThreadId());
              return new JobView(
                  join.invocationId().toString(),
                  JobKind.SUBAGENT,
                  fact.stopped() ? JobStatus.STOPPING : JobStatus.RUNNING,
                  join.title(),
                  join.toolCallId(),
                  fact.model(),
                  fact.modelIdentity(),
                  activity(fact),
                  fact.waitingJobs(),
                  fact.turns(),
                  fact.toolCalls(),
                  join.childThreadId(),
                  join.createdAt(),
                  null,
                  null,
                  !fact.stopped());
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
