package fun.fengwk.kkstudio.harness.spi.store;

import java.util.UUID;

/**
 * 一个未冻结子任务的批量展示事实。
 *
 * <p>{@code turns} 与 {@code toolCalls} 由子 Thread head 与源命令 applied Entry
 * 父位置的路径累计量差值得出，起点与范围一致；统计对象分别是 INPUT / CONTINUATION TURN_START 与 ASSISTANT
 * 消息发起的工具调用，不含此前续接历史、COMPACTION/STOP 轮或工具结果消息。
 *
 * <p>{@code childJoins} 与 {@code shellJobs} 分别是子 Thread 直接未完成的通知子 Join 数和未完成后台 Shell 数，不做活动状态裁剪。
 */
public record ChildJobFacts(
    UUID childThreadId,
    boolean stopped,
    int turns,
    int toolCalls,
    String toolName,
    String argumentsJson,
    int childJoins,
    int shellJobs) {}
