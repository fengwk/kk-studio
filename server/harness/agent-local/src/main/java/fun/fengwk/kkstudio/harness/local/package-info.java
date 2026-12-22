/**
 * Local Agent turn planning and host reconciliation. The Worker performs host I/O outside the
 * Harness transaction; its journal port owns the atomic commit boundary before each ACK.
 *
 * <p>LocalStepProtocol、LocalStepCheckpoint 与 LocalStepProjector 提供尚未接入 Worker 的 v5
 * 纯步骤投影：只解码事实、维护不可变检查点并返回有序历史动作，不访问数据库、时钟或网络。调用方负责分配记录 ID、 原子保存动作与检查点，以及按执行 ID 和原生 callId 派生工具
 * invocationId。投影器记录原生步骤、任务回执、追加输入、等待、压缩与结束事实，不要求调用方再次唤醒原生程序；seq 缺口通过保留已收到内容并重新对齐边界恢复；LocalStepView
 * 提供同源的只读快照。
 */
package fun.fengwk.kkstudio.harness.local;
