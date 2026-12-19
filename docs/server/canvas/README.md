# Canvas

Canvas 是建立在 Platform 之上的图形编辑与工作流执行应用：用户在画布上组织资源节点与 Function 节点，Function 节点显式调用插件能力，并将产物保存为受管资源。

```mermaid
---
title: Canvas 模块分层
---
block-beta
  columns 1

  block:rt["apps/canvas/runtime（运行时与应用层）"]
    columns 3
    Graph["图模型与命令规划"]:::info
    Guard["资源保护与深删"]:::info
    Run["Function 运行调度"]:::info
    Revoke["事件驱动撤权"]:::info
    HTTP["HTTP 接口"]:::info
    PG["PostgreSQL 持久化"]:::info
    Notify["变更通知"]:::info
  end

  SPI["apps/canvas/spi<br>Function 纯 SPI 与冻结契约"]:::ok

  block:infra["下层依赖"]
    columns 4
    Plat["Platform"]:::ok
    PlgAPI["Plugin API"]:::ok
    Wrk["Work"]:::ok
    Sch["Schema"]:::ok
  end

  rt --> SPI
  rt --> infra
```

## 应用与运行时层（`server/apps/canvas/runtime`）

运行时模块（[`server/apps/canvas/runtime`](../../../server/apps/canvas/runtime/pom.xml)）负责画布领域模型、持久化、任务调度、变更通知与 HTTP 适配，由 Web 装配进宿主。

### 图模型、原子命令与资源保护

围绕 `CanvasDocument`（单调 `revision` 游标）、`CanvasResourceNode`、`CanvasResource`、`CanvasGroup` 与投影引用 `CanvasReference` 建模：所有编辑经原子命令批校验幂等与冲突后提交，全部画布表外键采用限制删除策略并按固定锁序显式深删，下载与预览通过短期预签名地址保护。

图聚合、命令规划、深删保护与 Revision 通知设计见 [图模型与命令机制](graph-and-commands.md)。

### 函数运行调度与事件撤权

围绕 `CanvasFunctionRun` 管理异步插件调用生命周期：启动时冻结函数定义、参数引用快照与输入资源保护边（pin），在数据库事务外流式执行并物化产出，崩溃或外部状态不明一律转为 `UNKNOWN` 等待人工核查；账号停用或成员移出后，监听器在独立短事务中停止失权任务或标记待核查。Worker 还会独立复核发起账号，防止旧任务在账号恢复后继续。

两阶段执行、人工核查与事件撤权设计见 [函数运行时与调度](function-runtime.md)。

## 扩展契约层（`server/apps/canvas/spi`）

纯扩展契约模块（[`server/apps/canvas/spi`](../../../server/apps/canvas/spi/pom.xml)）不依赖 Platform，定义函数适配器、参数 Schema、输出槽位、冻结运行计划与受控执行上下文，供构建期插件声明并交付画布能力。

命令与冲突枚举、Schema 限额、HTTP 路由、运行参数与测试入口见 [Canvas 规格契约](spec.md)。

## 关键架构约束

- **单向依赖**：Platform 不依赖 Canvas；构建期插件只依赖 Canvas SPI 与 Platform Plugin API，不感知画布运行时与数据库表。
- **未结算运行禁改禁删**：节点存在 `READY` / `RUNNING` / `UNKNOWN` 运行时禁止修改节点资源、函数或删除画布，通过输入输出 pin 保护在途二进制文件。
- **不确定状态不自动重提**：进入外部提交阶段后遇崩溃或异常若无法证明未提交，一律保留 `UNKNOWN` 供人工核查，杜绝重复计费调用。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
