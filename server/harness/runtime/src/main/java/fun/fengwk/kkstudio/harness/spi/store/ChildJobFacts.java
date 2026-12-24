package fun.fengwk.kkstudio.harness.spi.store;

import java.util.UUID;

/** 一个未冻结子任务的批量展示事实；历史计数从该 Job 源命令的 applied Entry 起算。 */
public record ChildJobFacts(
    UUID childThreadId,
    boolean stopped,
    String model,
    String modelIdentity,
    int turns,
    int toolCalls,
    String toolName,
    String argumentsJson,
    Integer waitingJobs) {}
