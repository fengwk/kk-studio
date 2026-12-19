# KK Studio 文档

第一次了解 KK Studio，先读[系统设计](system-design.md)。它用一次修复测试的过程说明浏览器、服务端和执行环境怎样协作，接着解释权限、存储和故障恢复。

## 按任务阅读

| 想做什么 | 从哪里开始 |
| --- | --- |
| 在本机启动并完成第一次对话 | [项目 README](../README.md) |
| 理解对话、画布和 IDE 如何在同一个页面工作 | [Client Web](client/web/README.md) |
| 查空间权限、Agent 执行、任务调度或插件 | [Server](server/README.md) |
| 了解宿主机怎样运行命令和原生 Agent | [Environment](environment/README.md) |
| 接入一台机器或排查离线问题 | [Environment Daemon 安装与运行](operations/environment-daemon.md) |
| 部署服务、配置集群或维护数据库 | [部署与运行](operations/deployment.md) |
| 理解中继、直连和授权 | [连接与能力架构](connection-and-capabilities.md) |
| 查传输帧格式、加密和流量控制 | [Mux 协议](mux.md) |
| 修改源码、测试或维护文档 | [开发者手册](dev/README.md) |

## 参考文档

- [脚本入口索引](../scripts/README.md)：按用途查找开发、验证与运维命令
- [Security Policy](../SECURITY.md)：私密报告安全漏洞
- [Apache License 2.0](../LICENSE)：使用、修改和分发条款
