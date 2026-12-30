---
name: kk-cli
description: 在 KK Studio 执行环境中发现技能包、查询会话与分支、协作处理任务，或将分支成果合并到目标工作区时使用。
---

仅在当前任务提供 Shell 时使用。运行 `kk-cli --help` 查看可用分组，逐级加 `--help` 查看已授权命令及参数，例如 `kk-cli thread --help`、`kk-cli thread branch show --help`。只使用当前帮助列出的命令，写权限不包含读权限。没有可用命令、权限不足或需要人工确认时，向用户说明阻塞点，不代为确认。

- 发现技能：`kk-cli skill list` 查看包名与用途，`kk-cli skill list builtin` 查看内置技能。将 `builtin` 换成所选包名，按返回的绝对路径读取匹配的 `SKILL.md`，相对引用从该文件所在目录解析。
- 会话协作：用 `kk-cli thread branch list` 查看当前会话分支，用 `kk-cli thread branch show` 核对当前线程；查看其他分支时在 `show` 后传线程 ID。需要协作者执行时，明确交付物、可写范围与验证条件；收到回复后核对实际结果，不以发送成功当作任务完成。
- Merge：需要比较或合并分支成果时，先读 [合并工作流](references/merge.md)。
