# 文档入口

KK Studio 文档按 **系统架构 → 角色架构（Server / Client / Environment）→ 子模块架构 → Design → Spec** 严格自上而下分层组织。本页仅提供顶层入口，各端与细节文档从对应上级逐层进入。

| 入口 | 作用 |
| --- | --- |
| [系统设计](system-design.md) | 全系统抽象角色、协作架构、三端架构总览与基础设施选型（架构唯一根入口） |
| [开发者手册](dev/README.md) | 本地开发环境、架构边界门禁、测试与 CI 以及文档维护规范 |
| [连接与能力架构](connection-and-capabilities.md) | 跨角色长连接协议、中继与 P2P 路线、授权与能力协商 |
| [Mux](mux.md) | 三端共用的双向多路复用、Noise IK 加密与三层流控线协议 |
| [部署与运行](operations/deployment.md) | 构建打包、容器镜像、生产部署拓扑与数据库维护 |
| [Environment Daemon 安装与运行](operations/environment-daemon.md) | 宿主机守护进程安装、绑定、更新、恢复与排错 |

## 项目外部入口

- [项目 README](../README.md)：快速启动与首次运行指南
- [脚本入口索引](../scripts/README.md)：仓库自动化脚本清单与使用说明
- [Security Policy](../SECURITY.md)：安全漏洞披露渠道
- [Apache License 2.0](../LICENSE)：开源许可声明
