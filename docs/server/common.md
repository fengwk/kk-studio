# Common

[`server/common`](../../server/common/pom.xml) 是全仓最底层的公共契约模块，只依赖 JDK 与 Jackson 3，不依赖任何业务模块也不持有业务状态。它把全仓共用的基础格式、错误分类、严格 JSON、资源引用、输入 Schema 与调度/通知抽象统一起来，避免各模块重复定义或各执一套校验口径。

```mermaid
---
title: Common 12 个基础包
---
block-beta
  columns 1

  block:val["基础值类型与编码（5 包）"]
    columns 5
    P1["id"]:::info
    P2["number"]:::info
    P3["hash"]:::info
    P4["time"]:::info
    P5["uri"]:::info
  end

  block:contracts["独立公共契约（7 包）"]
    columns 4
    P6["error<br>领域错误"]
    P7["json<br>严格 JSON"]
    P8["resource<br>资源引用"]
    P9["result<br>结果载荷"]
    P10["schema<br>输入校验"]
    P11["work<br>调度状态"]:::ok
    P12["notification<br>事务通知"]:::ok
  end
```

## 基础值类型与编码

源码位于 [`server/common/src/main/java/fun/fengwk/kkstudio/common`](../../server/common/src/main/java/fun/fengwk/kkstudio/common)，所有公开边界统一复用以下基础格式校验：

| 包 | 解决什么问题 | 核心契约 |
| --- | --- | --- |
| `id` | 统一 UUID 文本规范 | 强制规范小写 UUID 往返解析，杜绝大小写或格式混用 |
| `number` | 避免前端 64 位整数精度丢失 | 规范无符号、无前导零的十进制 `long` 字符串解析与校验 |
| `hash` | 统一内容指纹口径 | 规范 64 位小写十六进制 SHA-256 摘要校验 |
| `time` | 统一全仓时间精度 | 强制毫秒精度时钟与时间戳截断，与数据库 `timestamptz(3)` 一致 |
| `uri` | 防止 URL 编码歧义 | 按 RFC 3986 unreserved 规则编码（空格编为 `%20`），同时安全用于路径段与查询参数 |

## 领域错误模型（`error`）

业务代码与 HTTP 协议解耦，通过 `error` 包统一抛出领域异常，携带稳定错误分类码、大写 `reason` 与版本冲突坐标，由 Web 入口统一映射为 RFC 9457 `application/problem+json` 响应。

## 严格 JSON 与有界输出（`json`）

- **拒绝歧义 JSON**：全局严格编解码器显式开启重复键拒绝、尾随内容拒绝与 `BigDecimal` 精确浮点解析（不经 `double` 退化精度）。对象规范化入口把空白或 `null` 归一为 `"{}"`，普通 JSON 校验保留原文本不变。
- **流式字节上限保护**：提供带 UTF-8 字节计数的流式输出流（`BoundedOutputStream` 超限时立即原子中止并抛出 `LimitExceededException`）与有界 JSON 写出器（`BoundedJsonWriter` 超限时捕获中止并返回 `null`），防止大结果先在内存中展开撑爆堆内存。
- **中性只读参数读取**：供历史记录渲染读取工具调用参数，遇畸形或缺失字段返回空值而不抛异常，绝不改写已持久化历史事实。

## 资源引用与 URI 校验（`resource`）

所有文件、上传与媒体引用统一使用 `ResourceRef`（含 `uri`、`mediaType` 及可选 `name`、`size`、`sha256`）。构造与反序列化共享同一套严格校验：URI 必须为 ≤ **128 KiB** 的规范 ASCII（拒绝相对路径、大写 scheme、控制字符与非规范百分号转义），仅放行 5 类 scheme：

| Scheme | 必填校验 | 语义与权限边界 |
| --- | --- | --- |
| `resource://files/<uuid>` | `size` + `sha256` | 对象存储中的正式持久 Blob；仅作定位标识，读取前须校验会话或画布持有权限 |
| `blob-upload:<uploadId>` | `size` + `sha256` | Daemon 直传对象存储后的瞬时上传引用，须经上传确认契约转为会话持有 |
| `data` | `size` + `sha256`（解码 ≤ **64 KiB**） | 内联小数据；前缀须精确匹配 `<mediaType>,` 或 `<mediaType>;base64,` 并核对解码摘要 |
| `http` / `https` | `size` 与 `sha256` 可空 | 要求小写 host，禁止 userinfo、query、fragment、默认端口与 `.` / `..` 路径段 |

## 封闭结果载荷（`result`）

统一工具与函数返回值的四类封闭载荷：

- 文本结果（非空文本）；
- JSON 结果（解析前限制 ≤ **1 MiB** UTF-8）；
- 二进制结果（防御性字节拷贝，可附带文本产物元信息）；
- 资源引用结果（引用 `ResourceRef`，预览文本 ≤ **16 KiB**）。

## 统一输入 Schema（`schema`）

- 节点模型限定 7 种基本类型（`String`、`Integer`、`Number`、`Boolean`、`Enum`、`Array`、`Object`），按字典序确定性编解码；
- 校验前先做输入归一化（把合法数字字符串转为整数或 `BigDecimal`，剔除可选字段的显式 `null`）；
- 校验失败固定输出 `argumentsJson does not match inputSchema: $.path <reason>`，便于工具调用方与前端定位字段。

## 纯调度状态机（`work`）

定义 `WorkState` 公共状态跃迁计算，使持久化队列的租约、唤醒版本与到期逻辑与 SQL 存储解耦，可独立单测。

## NotificationBus

`NotificationBus` 定义事务感知的发布订阅接口（`publish` / `publishAll` / `subscribe(topic, onMessage, onResync)`）：

- **与事务绑定**：发布动作登记在调用方当前数据库事务中，事务提交后投递、回滚则自动丢弃。
- **尽力提示、状态唯一**：通知是允许丢失的低延迟唤醒信号，而非可靠消息队列；订阅方在收到重连信号 `onResync` 或发现版本缺口时，必须回读数据库权威状态。

## 测试入口

所有格式边界、资源 URI、输入归一化、Schema 编解码与有界输出流的单元测试位于 [`server/common/src/test`](../../server/common/src/test/java/fun/fengwk/kkstudio/common)。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
