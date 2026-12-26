# KK Studio 文档

[系统设计](system-design.md)介绍浏览器、服务端和执行环境的协作方式，并以修复测试为例说明一次对话的执行过程、权限检查与故障恢复。

## 按任务阅读

| 任务 | 阅读入口 |
| --- | --- |
| 在本机启动并完成第一次对话 | [项目 README](../README.md) |
| 查看工作台布局、对话和 IDE 的交互设计 | [Client Web](client/web/README.md) |
| 查空间权限、Agent 执行、任务调度、插件或数据库表归属 | [Server](server/README.md) |
| 了解宿主机上的命令执行与原生 Agent 管理 | [Environment](environment/README.md) |
| 接入一台机器或排查离线问题 | [Environment Daemon 安装与运行](operations/environment-daemon.md) |
| 部署服务、配置集群或维护数据库 | [部署与运行](operations/deployment.md) |
| 理解中继、直连和授权 | [连接与能力架构](connection-and-capabilities.md) |
| 查传输帧格式、加密和流量控制 | [Mux 协议](mux.md) |
| 修改源码、测试或维护文档 | [开发者手册](dev/README.md) |

## 参考文档

- [脚本入口索引](../scripts/README.md)：按用途查找开发、验证与运维命令
- [Security Policy](../SECURITY.md)：私密报告安全漏洞
- [Apache License 2.0](../LICENSE)：使用、修改和分发条款
