# 定时排期与补偿调度

协作空间支持按固定时间或周期自动向 Agent 发起回合（如每日巡检、定时汇总）。所有定时触发的回合始终以**排期创建者（`owner_user_id`）**的身份执行，并复用统一持久化任务队列完成多节点容错调度（源码位于 [`server/apps/chat-space`](../../../server/apps/chat-space/pom.xml)）。

## 触发规则、时区与补偿窗口

- **两类触发器**：
  - `ONCE`：一次性本地日期与时刻触发（按声明的 `time_zone` 解释，同样受 DST 规则约束），执行或过期跳过后不再安排下一次。
  - `REPEAT`：频率可选 `DAILY`（每天）、`WEEKDAYS`（周一至周五）、`WEEKLY`（每周）、`HOURLY`（每小时）或 `CRON`（5 段 Cron 表达式），按排期声明的 IANA 时区（如 `Asia/Shanghai`）计算本地触发时间。
- **夏令时（DST）确定性映射**：采用固定规则处理春季时间跳跃（缺失时刻）与秋季回拨（重叠时刻），防止同一逻辑时刻重复触发或无故漂移。
- **故障补偿窗口（`catchUpMinutes`）**：节点重启或短暂故障恢复后，若错过的最近一次触发点距当前时间不超过 `catchUpMinutes`（范围 `0–1440` 分钟，省略时默认 `10` 分钟，`0` 表示关闭补偿、只安排未来的下一次触发），仍按原逻辑触发点补跑一次。
- **无副作用预览**：`POST /api/chat-spaces/{spaceId}/schedules/preview` 按给定触发器与时区返回未来触发预览时间，不写数据库。

## 三类目标模式

所有排期均必填 `agent_id`、`message` 与 `time_zone`，按 `target_type` 分为三类：

| 目标模式 | 必填引用 | 触发时的运行行为 |
| --- | --- | --- |
| **`NEW_SESSION`** | `environment_id`、`cwd`（`group_id` 可空，默认根目录） | 每次触发在目标环境与目录下新建独立 `Session` 并原子提交首轮输入 |
| **`CONTINUE`** | 已有 `harness_session_id`、`thread_id` | 向目标 `Thread` 追加新一轮输入；若目标线程正忙则记为 `SKIPPED`，不阻塞队列 |
| **`BRANCH`** | 已有 `harness_session_id`、`thread_id` | 基于目标公开分支新建执行根 `Thread` 并发起首轮输入，沿用原会话的环境与 `cwd` |

## 与 `durable_work` 协同及可逆暂停机制

排期表不冗余存下一次触发时间——**所有待触发时刻唯一保存在 `durable_work('SCHEDULE', schedule_id).available_at`**：

```mermaid
---
title: 定时排期触发流程
---
flowchart TD
  Work["认领 durable_work<br>('SCHEDULE', id)"] --> Auth["复核空间 · 创建者 · 资产"]
  Auth -- "空间归档、账号停用<br>或触发点不晚于恢复时间" --> Next
  Auth -- "失权或资产已删除" --> Suspend["置 enabled=false<br>删闹钟不记运行行"]
  Auth -- "有效" --> Prep["事务外探测宿主<br>准备待提交回合"]
  Prep --> Submit["短事务提交<br>occurrence_key 去重"]
  Submit --> Next["计算下次触发<br>更新 durable_work"]
```

- **唯一去重与运行结局**：`chat_space_schedule_run` 通过 `(schedule_id, occurrence_key)` 唯一约束防止同一触发点或手动立即运行被重复提交。每次运行记录 `SUBMITTED`（已提交给 Harness）、`SKIPPED`（目标线程忙或过期跳过）或 `NOT_SUBMITTED`（提交阶段环境离线或不可达等非失权失败）；它只代表提交动作本身，不代表后续模型推理成败。
- **空间归档**：归档和取消归档只改变空间状态。排期在到期与提交时复核空间是否存在且可写。空间归档中或触发点不晚于最近一次取消归档时间时，直接推进到下一次未来触发，不写运行记录；一次性排期不再安排。
- **账号停用与恢复**：账号事件不修改 `enabled` 或闹钟。到期时复核创建者、关联 Agent 所有者及目标 Environment 所有者（续聊和分支取目标会话的环境）。任一账号仍停用，或触发点不晚于这些账号最近的 `reenabled_at`，该触发点不写运行记录，排期推进到下一次未来触发；一次性排期没有下一次触发。晚于恢复时间的触发点仍适用正常补偿窗口。提交前再次复核，以处理已认领的排期在准备期间遇到账号停用或恢复的情况。
- **不可逆失权（置 `enabled = false`）**：移出成员、取消资产共享或删除 `Environment`/`Agent` 会把关联启用排期永久置为 `enabled = false` 并删掉闹钟（保留历史定义与运行记录，不新增 `NOT_SUBMITTED` 行）；后续即使重新加人或重新共享也不会自动重启，需由排期创建者本人显式重新启用（空间 `OWNER` 仅可暂停或删除他人排期，不可代为编辑、重新启用或手动运行）。

## HTTP 路由速览

统一前缀 `/api/chat-spaces/{spaceId}/schedules`：

| 路径 | 方法 | 说明 |
| --- | --- | --- |
| `/` | `GET` / `POST` | 列出空间排期；新建排期（必填规范小写 `Idempotency-Key`） |
| `/preview` | `POST` | 预览未来触发时刻（不落库） |
| `/{id}` | `PATCH` / `DELETE` | 局部编辑或启停排期（请求体 `expectedVersion` CAS）；删除排期（查询参数 `expectedVersion` CAS） |
| `/{id}/runs` | `GET` / `POST` | 按 `before` 游标分页查运行历史；立即手动触发一次（必填 `Idempotency-Key`） |

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动
- [Durable Work](../work.md)：统一持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
