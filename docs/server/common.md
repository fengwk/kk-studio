# Common

[Common](../../server/common/pom.xml) 定义 Server 各模块共用的格式和校验规则。例如，资源引用格式正确只说明它能被解析；会话是否持有该文件、当前用户能否下载，仍由业务模块判断。Common 只依赖 JDK 和 Jackson 3，不保存业务状态。

## 基础值类型与编码

[基础类型源码](../../server/common/src/main/java/fun/fengwk/kkstudio/common)按值的用途分包：

| 包 | 用途 | 核心契约 |
| --- | --- | --- |
| `id` | 统一 UUID 文本规范 | 强制规范小写 UUID 往返解析，杜绝大小写或格式混用 |
| `number` | 避免前端 64 位整数精度丢失 | 规范无符号、无前导零的十进制 `long` 字符串解析与校验 |
| `hash` | 统一内容指纹口径 | SHA-256 摘要必须是 64 个小写十六进制字符 |
| `time` | 统一全仓时间精度 | 强制毫秒精度时钟与时间戳截断，与数据库 `timestamptz(3)` 一致 |
| `uri` | 防止 URL 编码歧义 | 按 RFC 3986 unreserved 规则编码（空格编为 `%20`），同时安全用于路径段与查询参数 |
| `text` | 外部只读文本与 JSON 树的 NUL 替换边界 | `NullCharacters.replace` 把 U+0000 替换为 U+FFFD，无 NUL 时返回原实例并保留 JSON 原文；`firstNullPath` 返回首个含 NUL 的字段路径 |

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

- 文本结果（可为空字符串，不可为 null）；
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
- **通知可能丢失**：建立连接、重连或发现投递缺口时调用 `onResync`。订阅方重新读取业务状态或唤醒调度器检查待办，通知总线不重放消息。

## 测试入口

所有格式边界、资源 URI、输入归一化、Schema 编解码与有界输出流的单元测试位于 [`server/common/src/test`](../../server/common/src/test/java/fun/fengwk/kkstudio/common)。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
