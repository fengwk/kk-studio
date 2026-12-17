# Plugins

[`server/plugins`](../../server/plugins/pom.xml) 聚合四个基于 [Platform Plugin API](platform-plugin-api.md) 实现的构建期插件模块，由 [`server/web/pom.xml`](../../server/web/pom.xml) 的运行期依赖决定发行物包含集合。每个插件通过自动配置注册安装定义，并按类型向宿主交付独立 `PluginTool` 或 Canvas Function 适配器。

```mermaid
---
title: 内置插件清单
---
block-beta
  columns 2
  Host["Platform 插件宿主"]:2
  C["comfyui · StaticKey<br>Canvas：MiniMax H3"]
  M["media · None<br>Canvas：image.crop"]
  O["opencli · StaticKey<br>Canvas：gpt-image-2 · seedance"]
  MV["minimax-mavis · DeepLink<br>15 项 PluginTool"]
```

## 内置插件总览

| 插件（模块） | 认证方式 | 能力交付 | 核心特点 |
| --- | --- | --- | --- |
| [`comfyui`](../../server/plugins/comfyui/pom.xml) | `StaticKey`（`apiKey`） | Canvas Function（`minimax-h3-ref2va`） | 驱动受控工作流，通过 `agentIdFields` 声明个人零工具 Builtin Agent 执行 Prompt 策略任务 |
| [`media`](../../server/plugins/media/pom.xml) | `None` | Canvas Function（`image.crop`） | 本地无网络图像矩形裁剪，预检宽高（≤ 16384）与总像素（≤ 4000 万），输出 PNG |
| [`minimax-mavis`](../../server/plugins/minimax-mavis/pom.xml) | `DeepLink` + 自动续期 | 15 项 `PluginTool` | 网页与图片搜索、多模态理解、ASR/TTS、音色枚举与内容生成 |
| [`opencli`](../../server/plugins/opencli/pom.xml) | `StaticKey`（`apiKey` + 可选 `instanceId`） | Canvas Function（`gpt-image-2`、`seedance2.0*`）+ 连接检查 | 桥接 OpenCLI Hub，支持只读连通性检查与原 Hub 绑定恢复 |

## 执行期插件工具机制

Agent 在活跃回合内通过 `kk-cli plugin list` 发现工具、通过 `kk-cli plugin call` 发起调用：

- **用户作用域租约**：Server 从冻结执行记录解析发起人与会话，按 `(ownerUserId, pluginId)` 租用个人实例，禁止跨用户调用。
- **有界文件直传与落盘**：文本/枚举参数支持有界 UTF-8 文件读取。文件类参数先经签名 PUT 流式直传并校验大小与 SHA-256 后改写为操作级资源引用。返回的文件产物经签名 GET 校验并原子发布到冻结工作区受管 Temp，仅输出绝对路径而不暴露签名地址。
- **不确定结果不重放**：成功时将产出转为会话持有并释放暂存上传，失败时直接释放。结果不明时短期保留输入与暂存产出，查询仅读原回执，不重放执行。

## 各插件核心契约

- **ComfyUI（`comfyui`）**：支持 `enabled`、`baseUrl`（默认 `http://127.0.0.1:8188`）、`authMode`（`NONE` / `BEARER`）、超时轮询与工作流模板配置；可选通过 `promptAgentId` / `promptMaxWaitMillis` 调用个人零工具 Builtin Agent（无 Environment，成员撤权或账号停用时随画布撤权联动停止）。出站直连校验后的固定 IP，不经系统 HTTP 代理且不自动跟随重定向。
- **Media（`media`）**：仅配置 `enabled`（默认 `true`），零凭据、零网络外联；仅处理已授权的本地对象存储资源，先读图像头核对单边与总像素上限再解码裁剪输出 PNG。
- **MiniMax Mavis（`minimax-mavis`）**：采用固定 `CN` / `EN` 区域的 `DeepLink` 两阶段授权与后台租约自动续期。普通配置仅含 `enabled`（默认 `true`），HTTPS 直连固定 IP、不跟随重定向且不确定结果不重放。提供 15 项 `PluginTool`：
  - 搜索与提取：`mavis_web_search`、`mavis_extract_web`、`mavis_image_search`、`mavis_reverse_image`；
  - 多模态理解：`mavis_understand_image`、`mavis_understand_audio`、`mavis_understand_video`；
  - 语音与音色：`mavis_asr`、`mavis_tts`、`mavis_tts_batch`、`mavis_list_voices`；
  - 内容生成：`mavis_generate_image`、`mavis_generate_music`、`mavis_submit_video`、`mavis_query_video`。
- **OpenCLI（`opencli`）**：`apiKey`（修改 `baseUrl` 须清除旧凭据）与可选受保护 `instanceId` 仅经 Secret API 管理。支持只读连接检查、固定 IP 直连、单调总截止时间与看门狗关流，以及响应与 Header 全程脱敏。检查点绑定规范化 Hub 源与外部任务 ID，仅在同 Hub 下恢复或取消。Seedance 仅在 Hub 终态明确证明 `submitted: false` 且提交计数为 0 时判定未创建，其余不确定状态一律进入 `UNKNOWN` 等待人工核查。

## 验证入口

四个插件模块各自的单元测试与本地模拟 HTTP 测试位于 [`plugins/`](../../server/plugins/pom.xml) 下各子模块的 `src/test` 目录，覆盖配置校验、凭据刷新、工具定义、出站隔离与恢复语义。

## 参考文档

- [Platform Plugin API](platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [Canvas 规格契约](canvas/spec.md)：Canvas 命令与冲突枚举、Function 限额、HTTP 路由与持久化表字段
- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[Server](README.md) · [系统设计](../system-design.md)
