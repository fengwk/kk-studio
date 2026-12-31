# 第一个改动：给接口加字段并显示

编辑内置 Agent 时，怎样让用户看出哪些工具是只读的？给工具目录的每一项增加布尔字段 `readOnly`，只在值为 `true` 时显示标记。它反映工具声明的副作用级别，不改变选择、授权或执行逻辑。

同一个字段怎样到达页面？实线表示运行时数据流，虚线表示开发时生成和检查类型。

```mermaid
---
title: 字段来源
---
flowchart TD
  A["工具描述"] --> B["查询服务填充响应对象"]
  B --> C["工具目录 JSON"]
  B -. 类型与序列化规则 .-> D["前端接口类型"]
  C --> E["工具候选项"]
  D -. 类型检查 .-> E
  E --> F["名称旁的只读标记"]
```

生成类型不会更新正在运行的服务。先跑通原页面，改完再重启比较。

## 准备练习环境

1. 在干净的本地工作树执行 `git status --short`，确认没有要保留的改动。以下命令均在仓库根目录执行。
2. 按开发者手册准备 JDK 21（设置 `JAVA_HOME_21`）、Maven、Node 24、npm、Bash 4.4+、`curl`、`jq`、`lsof` 和 Docker Compose v2。控制器测试由 Testcontainers 启动 `postgres:17-alpine`，不使用开发库。
3. 按手册「准备本机数据服务」和「启动本机开发栈」依次操作。保留同一终端的数据库和对象存储配置、`DEV_KILL_PORTS=false` 和 `SPRING_PROFILES_ACTIVE=dev`，重启时还要用。若改了前端端口，同步调整下一步的地址。
4. 登录后打开 <http://127.0.0.1:5173/settings/agents>，点击「New Agent」（新建 Agent），选择「Built-in」（内置），在「Tools」（工具）下看「All」（全部）。空库提示缺少模型不影响查看，不必保存、配置模型或连接 Daemon。

## 定位代码

打开浏览器开发者工具的网络面板，刷新后再打开内置 Agent 编辑器，检查 `GET /api/platform/tools`：响应是数组，每项只有 `name` 和 `description`。用路径查入口，用响应对象（DTO）类型查消费者：

```bash
git grep -n '"/api/platform/tools"' -- server
git grep -n 'ToolCatalogEntryDTO' -- client/web/src client/web/browser-tests
```

| 职责 | 文件 |
| --- | --- |
| HTTP 入口 | [`ToolCatalogController`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/ToolCatalogController.java) |
| 查询与转换 | [`ToolCatalogQueryService`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/ToolCatalogQueryService.java) |
| 响应字段 | [`ToolCatalogEntryDTO`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/dto/ToolCatalogEntryDTO.java) |
| 前端请求 | [`toolsQuery`](../../client/web/src/shared/api/catalog-queries.ts) 调用 [`agentService.listTools`](../../client/web/src/shared/api/agent-service.ts) |
| 前端候选项 | [`agent-capability-candidates.ts`](../../client/web/src/features/catalog/agent-capability-candidates.ts) |
| 前端列表 | [`CapabilitySelectionPanels.tsx`](../../client/web/src/features/catalog/CapabilitySelectionPanels.tsx) |

Controller 只负责接收请求，业务逻辑放在 Service。[Web 过滤器](../../server/web/src/main/java/fun/fengwk/kkstudio/web/StudioAccountFilter.java)允许普通登录用户读取工具目录。查询服务先列出可选内置工具，再追加当前用户可用的插件 Direct Tool。环境中的 MCP 工具不在这个列表里。

## 修改服务端

在 `ToolCatalogEntryDTO` 中增加必填字段。类上的 Lombok `@Data` 会生成 `isReadOnly()` 和 `setReadOnly(...)`：

```java
/** 是否只读取数据，不产生副作用。 */
private boolean readOnly;
```

在 `ToolCatalogQueryService.toDto` 返回前赋值，并在文件顶部加入 `import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;`：

```java
dto.setReadOnly(descriptor.sideEffect() == ToolSideEffect.READ_ONLY);
```

Maven 在测试前就检查格式。先只格式化本练习的 Java 文件，再运行两个相关测试：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl platform/runtime,web spotless:apply \
  '-DspotlessFiles=.*ToolCatalog(EntryDTO|QueryService|QueryServiceTest|ControllerTest)\.java'
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dtest=ToolCatalogControllerTest,ToolCatalogQueryServiceTest -Dsurefire.failIfNoSpecifiedTests=false
```

控制器测试在 `web`，查询测试在其依赖 `platform/runtime`，`-am` 同时构建上游模块。`failIfNoSpecifiedTests=false` 允许部分模块没有指定测试，所以要确认两个测试类确实执行了。

- [控制器测试](../../server/web/src/test/java/fun/fengwk/kkstudio/web/controller/ToolCatalogControllerTest.java)应在字段集合断言处失败。把期望改为 `Set.of("name", "description", "readOnly")`，同步方法名和注释，保留名称顺序、非空描述、排除内部工具和插件前缀的检查。
- [查询测试](../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/catalog/tool/ToolCatalogQueryServiceTest.java)的 `contribution` 目前把 **所有** 样例都设为 `READ_ONLY`。给它加 `ToolSideEffect` 参数并传入描述对象，`read` 和内部样例传 `READ_ONLY`，`write` 传 `IDEMPOTENT`（与 [FileTool](../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/tool/builtin/environment/FileTool.java) 一致，幂等写入不等于只读；均用 `ToolSideEffect` 限定）。在原断言后增加 `assertEquals(true, dtos.get(0).isReadOnly())` 和 `assertEquals(false, dtos.get(1).isReadOnly())`，防止实现恒为真或漏赋值。

重跑同一命令，两个类都通过再生成类型。

## 生成前端类型

[`TsContractArtifactTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/generated/TsContractArtifactTest.java) 从控制器签名和生产 HTTP Jackson 映射规则生成 [`contracts.ts`](../../client/web/src/shared/api/generated/contracts.ts)。默认逐字节比对；显式加更新参数才写回，不要手改：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -q -pl web -am test \
  -Dtest=TsContractArtifactTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dkkstudio.contract.generation.update=true
```

运行 `git diff -- client/web/src/shared/api/generated/contracts.ts`，应只在 `ToolCatalogEntryDTO` 多出 `readOnly: boolean`。去掉最后一个参数和上一行末尾的续行符再跑，确认只读比对通过。

不要用 `?` 掩盖缺字段。普通响应属性默认必填且非空；jspecify `@Nullable` 通常生成 `?: T | null`，强制始终输出时为 `T | null`。`long`/`Long` 传十进制字符串，`Instant` 传毫秒整数。自定义序列化例外、Protobuf 和能力 Schema 的完整生成步骤见[传输契约生成](../../scripts/dev/verify/generated-contracts/README.md)。

## 修改页面

1. 在 `agent-capability-candidates.ts` 的 `CapabilityOption` 中增加 `readOnly?: boolean`，并在 `buildToolCandidates` 中填入 `readOnly: tool.readOnly`。候选类型还用于子 Agent 和已选但缺失的条目，所以这里可选。权限页也复用 `buildToolCandidates`，只在 Agent 列表里渲染标记，保持权限页的选项和提交值不变。
2. 在[文案目录](../../client/web/src/shared/i18n/catalogs/resources.ts)中同时添加中英文，不要在组件里写死文字：

   ```ts
   'ai.catalog.form.readOnly': { 'en-US': 'Read-only', 'zh-CN': '只读' },
   ```

3. 在 `CapabilitySelectionPanels.tsx` 的 `CapabilityChoice` 中，把标记放在 `{option.name}` 所在的 `</code>` 后、`missing` 判断前：

   ```tsx
   {option.readOnly && <span className="inline-hint">{t('ai.catalog.form.readOnly')}</span>}
   ```

## 检查前端

```bash
npm --prefix client/web run typecheck
npm --prefix client/web run typecheck:test
npm --prefix client/web run test -- src/features/catalog src/features/settings/permission
npm --prefix client/web run lint
```

按 `typecheck:test` 报错补齐测试数据，包括 `AiAgentResourceForm`、`PermissionEditor` 的测试和浏览器夹具 [`SAMPLE_TOOLS`](../../client/web/browser-tests/catalog-editor-harness.tsx) 和 [`tools`](../../client/web/browser-tests/pickers-harness.tsx)。

在[候选项测试](../../client/web/src/features/catalog/agent-capability-candidates.test.ts)中给 `tool` 工厂加布尔参数并返回该属性。更新工具候选的完整对象期望：`shell`、`write` 为 `false`，`read` 为 `true`，保留去重、顺序和空描述断言。在[面板测试](../../client/web/src/features/catalog/CapabilitySelectionPanels.test.tsx)中用两个候选验证只有只读项显示标记。分别检查选项内的标记是否可见，不要假设工具名和标记之间有空格。重跑以上检查，确认类型、测试和 lint 都通过。

## 核对端到端契约

[工具目录用例](../../scripts/dev/verify/e2e/cases/seed-and-harness.mjs) `catalog.internal_tools_hidden` 也严格检查字段。将用例说明和 `assertExactFields` 的预期同步为 `name`、`description`、`readOnly`，按下表逐项断言布尔值。保留内置工具名单和内部工具排除检查。

同步[测试夹具](../../scripts/dev/verify/e2e/tests/api-contract-cases.test.mjs)，为每个条目设置正确的 `readOnly`，保留额外字段反例，补一个布尔值相反的反例。先运行 `node --test scripts/dev/verify/e2e/tests/api-contract-cases.test.mjs`。

即使只跑 API，单实例脚本也会启动自己的后端和 Vite，`--rebuild` 还会清理并重建同一份 JAR。在原终端停止本练习的开发进程，确认 `18081` 和 `5173` 空闲。仅为这次测试把 `dev` 切换为 `e2e`，脚本会创建独立的数据库和对象存储：

```bash
./scripts/dev/app.sh stop
SPRING_PROFILES_ACTIVE=e2e BACKEND_PORT=18081 FRONTEND_PORT=5173 \
  ./scripts/dev/verify/e2e/run.sh --rebuild --only catalog.internal_tools_hidden
```

在本次输出的报告目录中确认 `catalog.internal_tools_hidden` 执行且通过。

## 在浏览器中核对

在原终端确认仍使用 `dev`，重新打包并启动开发站点：

```bash
DEV_SKIP_PACKAGE=false ./scripts/dev/app.sh start
```

回到内置 Agent 的工具列表，刷新后先比响应，再比页面：

| 内置工具 | `readOnly` | 名称旁 |
| --- | --- | --- |
| `ask_user`、`find`、`grep`、`read` | `true` | 英文显示「Read-only」，切换中文显示「只读」 |
| `edit`、`shell`、`task`、`write` | `false` | 两种语言均无标记 |

目录还可能包含当前用户可用的插件工具，按各自响应判断。若响应无字段，先查重启和服务端映射；响应正确但没有标记，沿候选转换和[表单传参](../../client/web/src/features/catalog/AiAgentResourceForm.tsx)检查。

## 提交前

- 只格式化改过的 Java 文件，命令见开发者手册的「Java 格式与 Checkstyle」。
- 接口、限额或行为有变化时，更新对应模块的文档。这个练习应更新 `docs/server/platform/l2-catalog.md` 中 `GET /tools` 的字段说明。
- 按开发者手册的「贡献流程」提交。只做练习无需提交。用 `./scripts/dev/app.sh stop` 停止开发进程，核对 `git status --short` 和 `git diff` 后仅撤销自己的练习改动（包括生成物）。

## 其他改动从哪里开始

| 目标 | 先看 | 容易漏掉 |
| --- | --- | --- |
| 新增数据库字段 | [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) | 同步写入模块的数据模型文档；已有开发库不会自动升级，需要重建 |
| 新增系统设置 | [`SystemSettings`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/SystemSettings.java) | 设置页由服务端 Schema 生成表单，还要更新校验和配置导入导出 |
| 新增内置工具 | [内置工具源码](../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/tool/builtin) | 提示词、权限和副作用级别 |
| 新增插件 | [`OpenCliPlugin`](../../server/plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliPlugin.java) | 只依赖插件接口，在 Web 模块声明运行时依赖 |
| 修改 Daemon | [`environment/`](../../environment/README.md) | 必须升级项目版本，控制协议或能力变更还要更新契约 |

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
