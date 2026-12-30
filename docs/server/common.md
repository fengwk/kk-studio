# Common

[Common](../../server/common/pom.xml) 定义 Server 各模块共用的格式和校验规则。例如，资源引用格式正确只说明它能被解析；文件凭据是否有效、当前请求能否下载，仍由业务模块判断。Common 只依赖 JDK 和 Jackson 3，不保存业务状态。

## 基础值类型与编码

[基础类型源码](../../server/common/src/main/java/fun/fengwk/kkstudio/common)按值的用途分包：

| 包 | 用途 | 核心契约 |
| --- | --- | --- |
| `id` | 分配业务 ID，校验 UUID | `IdGenerator.nextId()` 返回正 `long`；请求键等 UUID 只接受规范小写文本，`UuidOrder` 按大端无符号字节序比较，与 PostgreSQL 的锁定顺序一致 |
| `number` | 避免前端 64 位整数精度丢失 | 实体 ID 只接受 `1` 到 `9223372036854775807` 的规范十进制字符串，不带符号、空白和前导零；允许从零开始的版本、计数另行校验 |
| `hash` | 校验内容摘要 | SHA-256 摘要必须是 64 个小写十六进制字符 |
| `time` | 统一全仓时间精度 | 强制毫秒精度时钟与时间戳截断，与数据库 `timestamptz(3)` 一致 |
| `uri` | 防止 URL 编码歧义 | 按 RFC 3986 unreserved 规则编码（空格编为 `%20`），同时安全用于路径段与查询参数 |
| `text` | 外部只读文本与 JSON 树的 NUL 替换边界 | `NullCharacters.replace` 把 U+0000 替换为 U+FFFD，替换后同一对象内重键则抛出 `IllegalArgumentException`。无 NUL 时返回原实例并保留 JSON 原文；`firstNullPath` 返回首个含 NUL 的字段路径 |

## 领域错误模型（`error`）

[`DomainException`](../../server/common/src/main/java/fun/fengwk/kkstudio/common/error/DomainException.java) 必须带 `DomainErrorCode`。`resource` 是内部资源标识；`reason` 是模块原因码，提供时须匹配 `^[A-Z0-9]+(_[A-Z0-9]+)*$`，否则抛出 `IllegalArgumentException`。业务冲突必须指定原因码；版本冲突提供 `expectedVersion` 与 `actualVersion`，调用方须刷新后再操作。字段校验失败可附 `errors`。Web 入口将领域异常映射为 `application/problem+json`。

## 严格 JSON 与有界输出（`json`）

- **拒绝歧义 JSON**：全局严格编解码器显式开启重复键拒绝、尾随内容拒绝与 `BigDecimal` 精确浮点解析（不经 `double` 退化精度）。`requireJsonObject` 把空白或 Java `null` 归一为 `{}`，拒绝 JSON 字面量 `null` 和其他非对象。普通 JSON 校验拒绝空白，成功时保留原文本。
- **按字节限制输出**：`BoundedOutputStream` 按写入的字节数计量，单次写入会越界时抛出 `LimitExceededException`，不撤销此前的写入。`BoundedJsonWriter` 边序列化边检查 UTF-8 字节数，超限返回 Java `null`，不返回截断的 JSON。
- **中性只读参数读取**：供历史记录渲染读取工具调用参数，遇畸形或缺失字段返回空值而不抛异常，绝不改写已持久化历史事实。

## 资源引用与 URI 校验（`resource`）

[`ResourceRef`](../../server/common/src/main/java/fun/fengwk/kkstudio/common/resource/ResourceRef.java) 构造与反序列化使用相同规则。字段不合法时构造器抛出 `IllegalArgumentException`。

- `mediaType` 必填，限 255 个 ASCII 字节，必须是无参数的小写 `type/subtype`，两部分均匹配 `[a-z0-9!#$&^_.+-]+`。
- `name` 可省略；提供时不得为空白或含 ISO 控制字符，最多 512 个 UTF-8 字节。`size` 为非负 `long`，`sha256` 为 64 个小写十六进制字符，是否必填见下表。
- `uri` 必填，限 128 KiB 的规范 ASCII，拒绝相对路径、大写 scheme、控制字符和反斜杠。百分号转义必须使用大写十六进制，不得编码 NUL、斜杠、反斜杠或 RFC 3986 非保留字符。`fileToken` 为随机小写 UUID，`uploadId` 为正十进制业务 ID。

| Scheme | 必填校验 | 语义与权限边界 |
| --- | --- | --- |
| `resource://files/<fileToken>` | `size` + `sha256` | 正式文件的读取凭据，不是 Blob ID。已登录用户或有效执行持完整链接可读，不依赖原会话权限；最后一条正式引用释放后凭据失效 |
| `blob-upload:<uploadId>` | `size` + `sha256` | Daemon 直传对象存储后的瞬时上传引用，须经上传确认契约转为会话持有 |
| `data` | `size` + `sha256`（解码 ≤ **64 KiB**） | 内联小数据；须以 `data:<mediaType>,` 或 `data:<mediaType>;base64,` 开头，Base64 正文必须与解码后再用标准 Base64 编码的结果完全一致。解码后核对长度和摘要。非 Base64 正文仅允许非保留字符和 `/` 原样出现，其余字节须规范转义 |
| `http` / `https` | `size` 与 `sha256` 可空 | host 非空且小写；显式端口限 1–65535 且不能是默认端口。禁止 userinfo、query、fragment 与 `.` / `..` 路径段。格式校验不提供 SSRF 防护 |

## 封闭结果载荷（`result`）

[`ResultContent`](../../server/common/src/main/java/fun/fengwk/kkstudio/common/result/ResultContent.java) 只允许三类结果：

- 文本结果（可为空字符串，不可为 null）；
- JSON 结果（解析前限制 ≤ **1 MiB** UTF-8）；
- 资源引用结果（`resource` 必填；可选 `preview` 限 16 KiB UTF-8；可选 `textMetadata` 中的 UTF-8 字节数 `totalBytes` 与物理行数 `totalLines` 均非负）。

工具输出超过配置限额时，`ToolOutputLimit` 提示模型：工具已经运行，只丢弃了输出，副作用可能已经发生。不能据此假定操作未执行。

## 统一输入 Schema（`schema`）

同一份工具参数为什么在一个入口通过，在另一个入口被拒绝？**归一化与校验是两次独立调用**。[`ToolArgumentCanonicalizer`](../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/tool/ToolArgumentCanonicalizer.java) 先归一化再校验；[`EnvironmentCapabilityCall`](../../server/harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCall.java) 直接校验。对声明为整数的字段，字符串 `"12"` 经归一化变为数字 `12`，直接校验则类型不符。

### 声明与处理顺序

- 节点模型限定 7 种基本类型（`String`、`Integer`、`Number`、`Boolean`、`Enum`、`Array`、`Object`），编码时 `properties` 和 `required` 按字典序排列，枚举值保留声明顺序。
- 根节点必须是对象。对象 Schema 显式声明 `properties`、`required` 和 `additionalProperties`。校验时先检查必填字段，再在 `additionalProperties=false` 时拒绝未声明字段，最后逐项检查已声明字段。
- `InputNormalizer` 递归处理对象与数组，只移除已声明的可选字段的显式 `null`。整数文本匹配 `-?\d+` 且能转为 `long` 才转换；数值文本匹配 `-?\d+(\.\d+)?([eE][+-]?\d+)?` 且能转为 `BigDecimal` 才转换。不能转换的字符串保留给类型校验。
- `InputValidator` 按 Unicode 码点检查字符串与字符串枚举的 `minLength`，枚举值还须在候选集中。普通字符串声明 `pattern` 时使用 Java 正则的 `find()`，匹配子串即可；要求匹配整串时需在表达式中限定边界。数组先检查 `maxItems`，再逐项校验。参数不匹配时抛出 `IllegalArgumentException`，消息格式为 `argumentsJson does not match inputSchema: <路径> <原因>`，例如路径 `$.files[0]`。

## 纯调度状态机（`work`）

[`WorkState`](../../server/common/src/main/java/fun/fengwk/kkstudio/common/work/WorkState.java) 接收调用方提供的时间，计算唤醒版本、租约和到期时间，不读数据库。`complete` 在认领版本仍是当前版本时返回空，表示可删行；有更新的唤醒时返回解除租约的状态。实际加锁与写表由 Work 负责。

## NotificationBus

`NotificationBus` 定义事务感知的发布订阅接口（`publish` / `publishAll` / `subscribe(topic, onMessage, onResync)`）：

- **与事务绑定**：发布动作登记在调用方当前数据库事务中，事务提交后投递、回滚则自动丢弃。
- **批量与订阅**：`publishAll` 按给定顺序登记，调用方限制批量大小。订阅持续到总线生命周期结束。
- **通知可能丢失**：建立连接、重连或发现投递缺口时调用 `onResync`。订阅方重新读取业务状态或唤醒调度器检查待办，通知总线不重放消息。

## 测试入口

在 [Common 单元测试](../../server/common/src/test/java/fun/fengwk/kkstudio/common) 中按包找边界用例。参数转换看 `InputNormalizerTest`，类型拒绝看 `InputValidatorTest`，不要用前者代替后者。资源构造看 `ResourceRefTest`，写出超限分别看 `BoundedOutputStreamTest` 与 `BoundedJsonWriterTest`。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
