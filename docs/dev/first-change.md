# 第一个改动：给接口加字段并显示

接口多返回一个字段、页面把它显示出来，这类改动会经过 Java、生成的前端类型、React 和两端测试。下面以一个练习走完全程：让工具目录说明哪些工具是只读的，并在编辑 Agent 时标出来。练习代码不需要提交，做完即可撤销。

```mermaid
---
title: 改动路径
---
flowchart TD
  DTO["1 · Java<br>DTO 与查询服务"] --> Test["2 · 服务端测试"]
  Test --> Gen["3 · 生成前端类型"]
  Gen --> UI["4 · 页面与文案"]
  UI --> Check["5 · 前端测试与类型检查"]
  Check --> Run["6 · 浏览器核对"]
```

先按开发者手册的「准备本机数据服务」和「启动本机开发栈」启动开发栈。以下命令都在仓库根目录执行，`JAVA_HOME_21` 指向 JDK 21。Java 测试用 Docker 启动临时 PostgreSQL，不会使用开发库。

## 定位代码

从页面请求的路径反查最快。在浏览器开发者工具中看到 `GET /api/platform/tools`，再搜索它：

```bash
git grep -n '"/api/platform/tools"' -- server
git grep -n 'ToolCatalogEntryDTO' -- client/web/src
```

| 职责 | 文件 |
| --- | --- |
| HTTP 入口 | [`ToolCatalogController`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/ToolCatalogController.java) |
| 查询与转换 | [`ToolCatalogQueryService`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/ToolCatalogQueryService.java) |
| 响应字段 | [`ToolCatalogEntryDTO`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/dto/ToolCatalogEntryDTO.java) |
| 前端候选项 | [`agent-capability-candidates.ts`](../../client/web/src/features/catalog/agent-capability-candidates.ts) |
| 前端列表 | [`CapabilitySelectionPanels.tsx`](../../client/web/src/features/catalog/CapabilitySelectionPanels.tsx) |

Controller 只负责接收请求，业务逻辑放在 Service。接口的权限由 Web 层统一检查，新增路径还要确认默认的登录和管理员规则是否合适。

## 修改服务端

在 `ToolCatalogEntryDTO` 中增加字段。字段默认必填且非空，可能为空时标注 jspecify 的 `@Nullable`：

```java
/** 是否只读取数据，不产生副作用。 */
private boolean readOnly;
```

在 `ToolCatalogQueryService.toDto` 返回前赋值，并导入 `ToolSideEffect`：

```java
dto.setReadOnly(descriptor.sideEffect() == ToolSideEffect.READ_ONLY);
```

运行两个相关测试：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dtest=ToolCatalogControllerTest,ToolCatalogQueryServiceTest -Dsurefire.failIfNoSpecifiedTests=false
```

`ToolCatalogControllerTest` 会失败，提示响应多了 `readOnly`。它逐项核对返回字段，防止接口无意间变化。这次是有意新增，所以把 `readOnly` 加进测试的期望集合，再在 `ToolCatalogQueryServiceTest` 中断言 `read` 为只读，然后重跑。

命令中的 `-am` 会一起编译上游模块。省略它，Maven 可能使用本机仓库里的旧模块。

## 生成前端类型

[`contracts.ts`](../../client/web/src/shared/api/generated/contracts.ts) 由 Java 接口生成，不要手改：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -q -pl web -am test \
  -Dtest=TsContractArtifactTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dkkstudio.contract.generation.update=true
```

`git diff` 中应只多出一行 `readOnly: boolean`。只改 HTTP 接口时用这条命令即可，改 Protobuf 或能力 Schema 时使用[完整生成脚本](../../scripts/dev/verify/generated-contracts/README.md)。

## 修改页面

1. 在 `agent-capability-candidates.ts` 的 `CapabilityOption` 中增加 `readOnly?: boolean`，并在 `buildToolCandidates` 中填入 `readOnly: tool.readOnly`。
2. 在[文案目录](../../client/web/src/shared/i18n/catalogs/resources.ts)中同时添加中英文，不要在组件里写死文字：

   ```ts
   'ai.catalog.form.readOnly': { 'en-US': 'Read-only', 'zh-CN': '只读' },
   ```

3. 在 `CapabilitySelectionPanels.tsx` 的工具名称后显示标记：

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

`typecheck:test` 会列出缺少 `readOnly` 的测试数据，包括浏览器测试夹具，逐个补齐。更新 `agent-capability-candidates.test.ts` 的期望值，让测试同时覆盖只读和非只读工具。

## 在浏览器中核对

Vite 会自动刷新前端改动，Java 改动需要重新打包：

```bash
./scripts/dev/app.sh restart
```

打开 <http://127.0.0.1:5173/settings/agents> 并新建 Agent，`ask_user`、`find`、`grep` 和 `read` 旁应显示只读标记，其余工具没有。切换语言，确认显示「Read-only」和「只读」。

## 提交前

- 只格式化改过的 Java 文件，命令见开发者手册的「Java 格式与 Checkstyle」。
- 接口、限额或行为有变化时，更新对应模块的文档。这个练习应更新 `docs/server/platform/l2-catalog.md` 中 `GET /tools` 的字段说明。
- 按开发者手册的「贡献流程」提交。只做练习时，用 `git diff` 确认改动后自行撤销。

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
