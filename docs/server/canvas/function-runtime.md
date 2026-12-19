# 函数运行时与调度

本篇说明 Canvas Function 的纯 SPI 扩展模型、两阶段异步运行状态机、人工核查恢复以及事件驱动撤权机制；精确的 Schema 限额、运行参数、路由与测试入口见 [Canvas 规格契约](spec.md)。

```mermaid
---
title: Function Run 状态流转
---
flowchart TD
  Start["READY（PENDING）"] --> Claim["RUNNING<br>SUBMITTING → SUBMITTED"]
  Claim -- "确定终态" --> Done["终态<br>SUCCEEDED / FAILED<br>CANCELLED"]
  Claim -- "崩溃 / 状态不明" --> Unk["UNKNOWN（保留 pin）"]
  Unk -- "原 Actor RESUME" --> Start
  Unk -- "resolve(FAILED / CANCELLED)" --> Done
```

## Function SPI 与目录冻结

- **能力声明与只读上下文**：插件通过纯 SPI 暴露函数定义（规范名、参数 Schema、输出槽位、引用策略）与生命周期钩子（预检、提交、执行、取消）。目录按用户插件快照合并插件贡献并计算稳定定义指纹，同时向平台投影可用函数清单。
- **冻结运行计划**：任务启动瞬间将函数定义、参数引用快照与预分配输出槽位全部冻结，后续配置或画布变动不影响在途任务；执行上下文只暴露检查点更新、运行态查询、带读取预算的输入流与输出物化接口，避免插件直接触碰数据库或对象存储细节。

## 两阶段执行与不确定状态恢复

1. **启动与输入保护**：启动接口在验证空间可写后按 `document → node → run` 顺序加锁，校验定义指纹与请求幂等键，登记运行记录、输入资源 `INPUT` pin 与持久化任务（`CANVAS_RUN`）。
2. **事务外流式执行与物化**：后台工作线程领取任务租约后，在数据库事务外读取输入资源、调用插件并暂存生成产物，再于短事务内校验租约并挂载 `OUTPUT` pin；全部槽位物化完成后整组替换节点资源，重复物化同一槽位幂等返回既有资源。
3. **不自动重提原则**：一旦进入 `SUBMITTING` 阶段，若节点崩溃或抛出的异常无法明确证明“尚未提交到外部服务”，运行一律转为 `UNKNOWN` 并保留全部 pin，禁止自动重提，避免外部计费服务被重复触发。
4. **人工核查（`resolve`，空间归档后仍允许结算）**：
   - 仍具备权限的原发起人可选择 `RESUME`（以 `SUBMITTED` 状态回到 `READY` 仅查询原外部任务结果），或选择 `FAILED` / `CANCELLED` 主动放弃；
   - 仅当原发起人不再具备资格时，同空间其他可见成员才可将其标记为 `FAILED` 或 `CANCELLED`，释放 pin 并解除节点阻塞。

## 事件驱动撤权

Function Run 启动时冻结发起人、所属空间及全局账号授权代次。账号停用通知即使晚于账号恢复，也能停止停用前受影响的 Run，不会停止恢复后新接收的 Run。Worker 在执行和写回时独立复核发起账号，即使通知丢失也能识别旧 Run。已经提交的外部任务可能继续运行，保留 `UNKNOWN` 供人工核查。

当账号停用或成员被移出空间时：

- 画布撤权监听器在原业务提交后的独立短事务中运行，并且执行顺序早于 Harness 撤权监听器，确保关联 Prompt 任务的来源记录仍然可见；
- 监听器锁定受影响运行、移除待领任务并推进画布 `revision`：尚未进入提交阶段的直接置 `FAILED` 并释放资源，可能已提交外部服务的保留 `UNKNOWN` 与 pin 等待人工核查，绝不以系统身份代调插件取消接口。

## 参考文档

- [Canvas 规格契约](spec.md)：Canvas 命令与冲突枚举、Function 限额、HTTP 路由与持久化表字段
- [Platform Plugin API](../platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [Durable Work](../work.md)：统一持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[Canvas](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
