# Agent Rules

本文件仅保留常驻行为原则、易踩坑的仓库级红线与文档入口；详细工具链、规范、命令与测试细则统一维护在 `docs/dev/`。

## Design and Refactoring

- **KISS / Less is More**：选择满足当前需求的最简单方案，不引入无实际用途的抽象、配置和扩展点。
- 仓库处于起步阶段，优先正确、干净的最终设计，不为历史代码、接口或数据保留兼容层、别名和双实现。
- 重构必须完整更新范围内的调用方、测试、Schema 和文档，删除被替代的代码、依赖与说明，不顺带重构无关功能。
- 允许通过配置导出、数据库重建和当前 Schema 初始化完成结构调整；这不授权操作已有部署或共享数据库，执行前须确认范围并保留备份。
- 保留外部输入校验、并发一致性、资源释放和凭据保护；不添加假设性防御、静默回退、异常吞噬或无依据的重试。

## Development and CI

- 日常开发本地只做与改动直接相关的静态检查、必要编译和定向测试，不默认执行全仓 Maven `verify`、前端全量覆盖率或完整浏览器回归。
- 本地快速检查通过后，按用户授权提交并推送；全量测试、覆盖率和跨平台验收由推送后的 CI 统一负责，推送后确认全量 CI 已触发（`dev` 默认仅构建镜像，不算全量验证）。
- CI 失败时优先定位失败项、定向复现和修复；不以跳过测试、降低覆盖率或忽略失败提速，CI 通过前不得宣称全量验证或发布完成。

## Code, Formatting and Security

- Java 代码体内禁止使用全限定类名（优先 import），所有控制流分支体（`if` / `else` / `for` / `while` / `do`）必须显式使用 `{}`。
- Java 格式化限于本切片实际改动的文件（显式指定 JDK，禁止顺手格式化无关文件）。
- 有意义的验证应固化为自动化测试，不为凑层次重复同一断言；关键逻辑改动关注核心路径覆盖率。
- 敏感数据门禁命中时只报告规则和位置，绝不回显敏感值。

## Daemon Release

- 修改 Daemon（包括影响其行为的共享模块、依赖或打包配置）时，必须升级项目版本；验证通过并合入 `main` 后，推送与版本一致的 `v<version>` tag 触发 Daemon Release。
- 必须确认新版 GitHub Release 及其归档与 SHA256 校验文件发布完成，不覆盖已有版本资产。

## Docs

- 新增、修改或重构任何文档前，先读 `docs/dev/docs-guide.md`，按产品、技术、运维选择写法。技术文档严格遵守 `Architecture → Design → Spec` 分层、自上而下 DAG 与 Spec 精度要求。
- 代码改动同步更新受影响文档，只描述当前生效状态，不写历史过程；改完后运行 `node scripts/dev/verify/repository/check.mjs` 与 `node scripts/dev/docs/build-html.mjs` 校验。

## Developer Documentation Map

- 文档入口：`docs/README.md`；产品概览：`docs/product/README.md`；运维指南：`docs/operations/README.md`
- 系统架构总览：`docs/system-design.md`
- 开发环境、日常循环、编码/格式细则与发布：`docs/dev/README.md`
- 架构红线、分层依赖、表归属与契约门禁：`docs/dev/architecture-rules.md`
- 定向测试、E2E、可靠性/性能/供应链与 CI：`docs/dev/testing-and-ci.md`
- 文档维护规范与离线 HTML 编译：`docs/dev/docs-guide.md`
