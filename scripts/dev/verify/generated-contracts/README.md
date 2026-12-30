# 传输契约生成

## HTTP 类型

前端的 HTTP 传输类型由
[contracts.ts](../../../../client/web/src/shared/api/generated/contracts.ts) 提供，它从各模块控制器签名与生产
HTTP Jackson 3 mapper 生成，漂移在 CI 中失败。生成器与产物测试在
[server/web/src/test/java/fun/fengwk/kkstudio/web/generated/](../../../../server/web/src/test/java/fun/fengwk/kkstudio/web/generated/)。

生成器以 `@RestController` 处理方法的 `@RequestBody`、路径及查询参数（请求方向）、返回值（响应方向）和错误响应上下文里的
结构化载荷为根，沿属性闭包收集 `fun.fengwk.kkstudio` 包下的 DTO 与枚举：

- 属性名、顺序与枚举 wire 值来自真实 mapper；除下文列出的存在性序列化器外，未标 jspecify `@Nullable` 的属性必填且非空。
- 写出方向 `@JsonInclude(ALWAYS)` 的可空属性写作 `T | null`，其它可空属性写作 `?: T | null`。
- Java `long`/`Long` 在所有 HTTP 方向都写作十进制字符串；`Instant` 是 epoch 毫秒整数。
- 会改变写出形态的定制（未登记的自定义序列化器、格式化、unwrapped、any getter、契约包外的对象类型）直接失败，
  不回退成 `unknown`。登记的序列化器包括：属性级 `DecimalStringSerializer` 把价格 decimal 写作 `string`；
  类级 `ModelPricingRuleDTOSerializer` 按 `type` 条件写出字段，因此该 DTO 只有 `type` 必填，其余字段可选。

Java 侧是 `@JsonTypeInfo` 密封接口（如交互、上传）时，生成器直接生成带判别字面量的子类型与联合；
`shared/api/contracts/*` 只保存生成物之外的客户端辅助别名、视图、工厂与事件载荷，其余代码直接从生成物导入，不手改生成物。

`API_RESPONSE_TYPES` 从返回类型生成 `void`、`text`、`blob` 标记。请求器默认读取 JSON；需要数据的路由不能用无正文成功响应代替。保存技能仓库时空选集删除的 204 由请求器单独处理。

## 控制协议与样例

控制协议源文件位于 [protocol/](../../../../server/platform/daemon-server/src/main/protocol/)：`control.proto` 定义通用消息和 Envelope，`host.proto` 定义能力宿主共享消息，`host_configuration.proto` 定义能力配置请求与结果，其余文件由各能力拥有。Java 由 Maven 的官方 protoc 在编译期生成；同一组 proto 生成 Go 与浏览器 TypeScript 模块。`environment/scripts/check-generated.sh` 用相同生成器重跑并比较
生成结果；Go golden round-trip 测试校验所有 Envelope 样例。原始注册握手 protobuf 样例位于
[golden/register](../../../../server/platform/daemon-server/src/main/protocol/golden/register)，由 `protoc --encode` 从同目录的
textproto 输入生成。同样方式生成 [golden/local-turn](../../../../server/platform/daemon-server/src/main/protocol/golden/local-turn) 中的 Local 回合控制与 `agent-turn` 样例，以及基础环境配置 [golden/environment-config.bin](../../../../server/platform/daemon-server/src/main/protocol/golden/environment-config.bin)（输入为同目录的 `environment-config.textproto`）。所有浏览器协议文件写入成功后，写模式会清理已没有对应 `.proto` 的受管 `*_pb.ts`。`write.sh` 更新这些样例，`check.sh` 在临时目录生成并比较，不修改工作树。

## 能力契约与版本

Capability JSON Schema 以 Java classpath 资源为唯一来源，
[capabilities.mjs](capabilities.mjs) 把它们同步到 `environment/internal/capability/schemas`。`check.sh` 遇到副本缺失、内容不一致或多余副本时失败，
`write.sh` 覆写副本。[capability-versions.json](../../../../server/platform/daemon-server/src/main/protocol/capability-versions.json) 记录每项能力的版本（`1` 至 `2147483647`）和契约源文件 SHA-256；Java 直接读取它，Go 内嵌生成副本。修改契约时，先递增受影响能力的版本，再运行 `write.sh` 刷新摘要和生成物。`host.proto` 的共享宿主消息变更会影响引用它的所有能力；`host_configuration.proto` 仅纳入 `local-agent` 和 `mcp` 的摘要；`lsp` 的协议源只包含 `host.proto`。

[版本检查](capability-versions.mjs)对基线中已有的能力禁止降版，源文件摘要变化时必须升版。控制协议版本不影响此规则。有效 Git 基线中没有清单时，可从 `1` 初建。

- `check.sh` 默认对照 `HEAD`；`write.sh` 未指定 Git 基线时优先参考 Go 副本。两者均可通过 `CAPABILITY_VERSION_BASE_REF` 指定基线，引用无法解析时失败。
- [镜像工作流](../../../../.github/workflows/docker-publish.yml)对 PR 使用与目标提交的合并基点，对推送优先使用推送前的提交。手动运行或推送前提交不可用时，取与 `origin/main` 的合并基点；若为当前提交则取父提交。最终基线不得等于候选提交。

## 本地运行时

[运行时 ID 清单](../../../../environment/localagent-bridge/runtime-ids.json)必须是非空数组，元素唯一且匹配 `^[a-z][a-z0-9-]{0,15}$`。[生成脚本](local-runtimes.mjs)据此写入 Java、Go 和 TypeScript 的运行时定义及 Go 探测数量上限。静态禁止技能或启动参数的规则只能引用清单中的 ID。`write.sh` 不修改数据库；须手动同步 [Schema](../../../../server/schema/src/main/resources/db/migration/V1__schema.sql) 中 `agent.runtime` 的取值约束，`check.sh` 会核对允许值集合。

## 校验（默认）

```bash
scripts/dev/verify/generated-contracts/check.sh
```

校验能力 schema、能力版本清单、本地运行时清单、Go 与浏览器 TypeScript protobuf 生成物、protobuf golden（原始注册握手、Local 回合和基础环境配置）和前端 HTTP 契约；缺文件、类型变化或产物被手改都会失败。

## 更新

```bash
scripts/dev/verify/generated-contracts/write.sh
```

重写前端 HTTP 契约、Go 与浏览器 TypeScript protobuf 生成物、protobuf golden（原始注册握手、Local 回合和基础环境配置）、能力 schema 副本、能力版本清单和本地运行时生成物。提交前必须人工审阅 diff，并同步更新依赖它们的前端细化、解码器与测试。

两个入口都需要 JDK 21（`JAVA_HOME_21`，回退 `JAVA_HOME`），并且只运行 `-f server/pom.xml -pl web -am` 的定向 reactor，
不替代全量验证。Go 协议生成还需要仓库要求版本的 `protoc` 与 `protoc-gen-go`。浏览器生成还需要 `protoc`、前端依赖提供的
`@bufbuild/protoc-gen-es`（v2）以及运行时 `@bufbuild/protobuf`。
