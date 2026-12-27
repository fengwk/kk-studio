# KK Studio 文档

KK Studio 是一个面向个人和团队的 Agent 工作台。第一次接触它，先读[产品概览](product/README.md)，看看如何把一件工作交给 Agent，再和同事一起推进。

## 使用产品

- [产品概览](product/README.md)：从一个项目开始，了解怎样组织工作、选择 Agent 和执行环境。
- [快速开始](../README.md#快速开始)：在本机启动服务，配置资源并发出第一条消息。
- [术语表](glossary.md)：对照界面、接口和代码里的概念。

## 理解和开发系统

先读[系统设计](system-design.md)，跟随一条消息了解各端怎样协作。要动手修改代码，从[开发者手册](dev/README.md)开始。

| 想了解什么 | 入口 |
| --- | --- |
| 工作台布局、会话和 IDE 交互 | [Client Web](client/web/README.md) |
| 权限、Agent 执行、调度和数据存储 | [Server](server/README.md) |
| 宿主机命令执行和本地 Agent 管理 | [Environment](environment/README.md) |
| 中继、直连和授权 | [连接与能力架构](connection-and-capabilities.md) |
| 数据帧、加密和流量控制 | [Mux 协议](mux.md) |

## 部署和维护

[运维指南](operations/README.md)按部署服务、接入计算机和排查离线问题列出操作入口。

## 参考文档

- [脚本入口索引](../scripts/README.md)：开发、验证与运维命令
- [Security Policy](../SECURITY.md)：私密报告安全漏洞
- [Apache License 2.0](../LICENSE)：使用、修改和分发条款
