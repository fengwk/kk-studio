# 函数运行时与调度

点击运行后，画布会记录这次请求，再由后台调用插件。如果外部服务可能已收到请求，但 Server 没拿到确认，直接重试可能再次计费。此时画布显示 `UNKNOWN`，保留输入和已生成的输出，等待人工核查。

```mermaid
---
title: Function Run 状态流转
---
flowchart TD
  Start["READY（PENDING）"] --> Claim["RUNNING<br>SUBMITTING → SUBMITTED"]
  Claim -- "确定终态" --> Done["终态<br>SUCCEEDED / FAILED<br>CANCELLED"]
  Claim -- "停机移交" --> Start
  Claim -- "提交中断 / 结果不明" --> Unk["UNKNOWN（保留 pin）"]
  Unk -- "原 Actor RESUME" --> Start
  Unk -- "resolve(FAILED / CANCELLED)" --> Done
```

图中 `READY` 表示等待调度。首次入队尚未提交（`PENDING`）；人工恢复或停机移交后再入队，若外部任务已提交则为 `SUBMITTED`，只查询不重提。

## Function SPI 与目录冻结

插件通过 SPI 声明函数名、参数 Schema、输出槽位、引用规则和预检、提交、执行、取消等操作。Server 根据用户的插件配置生成函数目录和定义指纹。插件通过受控上下文更新检查点、查询运行状态、按预算读取输入流和保存输出。

启动时冻结函数定义、参数引用和预分配的输出槽位。后台仍要找到发起人的原插件配置，提交前还要核对完整定义；不能换用其他成员的配置执行。

## 两阶段执行与不确定状态恢复

1. **接收请求**：校验空间可写，按 `document → node → run` 加锁。核对定义指纹和请求幂等键后，写入运行记录、输入资源保护记录（`INPUT` pin）和持久化任务（`CANVAS_RUN`）。
2. **外部提交**：后台领取租约，先记录 `SUBMITTING`，再在事务外调用插件。能确认未创建外部任务时记为失败；提交结果不明或重新领取时仍停在 `SUBMITTING`，转入 `UNKNOWN`。已确认提交的任务只查询原任务，不重复提交。
3. **保存结果**：在事务外流式读取输入、暂存产物，在短事务内校验租约并登记 `OUTPUT` pin。同一槽位重复写入返回已有资源，所有槽位就绪后才整组替换节点资源。

**停机移交**：Server 停机时，正在查询外部任务的运行退回 `READY`，其他节点接着查询同一个任务。正在提交的运行不中断，等提交确认后再退回；停机时限内仍未确认时才中断提交，结果转为 `UNKNOWN`。

**取消与核查**：原发起人取消在途运行时，若正处于 `SUBMITTING`，结果仍为 `UNKNOWN`。此时普通取消无效，须核对外部记录后通过 `resolve` 提交核查说明。空间归档后仍可按以下条件处理：

- **继续查询（`RESUME`）**：仅限仍能访问画布的原发起人。已标记撤权或账号授权代次失效的运行不能恢复。保留 pin 和输出槽位，重新排队查询原任务。
- **确认失败或取消（`FAILED` / `CANCELLED`）**：原发起人可结束本次运行，释放 pin。只有原发起人当前已无法访问画布时，其他能访问画布的成员才可代为结束。记录终态不代表外部服务已停止。

## 事件驱动撤权

启动时记录发起人、空间和账号授权代次。即使停用通知晚于账号恢复，也能区分停用前后的运行。后台在执行和写回时独立复核，避免漏收通知后继续使用旧授权。

撤权提交后，Canvas 在独立短事务中先于 Harness 检查直接失权的运行，并按活动执行根中确定的 Prompt 任务线程 ID 匹配所选空间内 `READY` / `RUNNING` / `UNKNOWN` 的运行；先于 Harness 处理可保证 Prompt 回合仍为活动而可被选中。监听器锁定受影响的运行，移除待领任务并推进 `revision`。尚未提交的置为 `FAILED` 并释放资源；可能已提交的保留 `UNKNOWN` 和 pin，不以系统身份代调插件取消接口。

## 参考文档

- [Canvas 规格契约](spec.md)：Canvas 命令与冲突枚举、Function 限额、HTTP 路由与持久化表字段
- [Platform Plugin API](../platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [Durable Work](../work.md)：统一持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[Canvas](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
