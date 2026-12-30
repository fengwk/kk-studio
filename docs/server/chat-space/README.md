# Studio

Studio 管理协作空间（Space）、个人工作台（Workbench）和定时任务（Schedule）。把同事加入空间，能让对方读到会话历史，却不会授权使用你的机器。把执行环境给对方使用，也不会让对方看到你的会话。

下图的箭头表示业务调用方向。Web 负责装配，IDE 不依赖 Studio 的目录和成员关系。

```mermaid
---
title: 职责分工
---
flowchart TD
  W[Web] --> D[空间目录]
  W --> B[个人工作台]
  W --> S[定时任务]
  S --> D
  D --> P[Platform 权限与执行协调]
  B --> P
  P --> H[Harness 会话和分支]
  P --> E[执行环境]
```

## 目录与授权

每个空间有唯一所有者。成员可以整理文件夹和会话，文件夹不划分可见范围。资产所有者直接授权给其他用户；使用者还需要有权使用会话绑定的执行环境。边界见[成员与资产授权](membership-and-sharing.md)。

登录用户可以在同一个标签中打开来自不同空间的分支和 IDE。Studio 保存标签顺序、分窗结构和内容引用；Web 客户端保留自己的选中位置、焦点和草稿。引用失效时按当前权限重新解析，不把布局当作授权。

## 创建与删除

从[空间入口](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/http/ChatSpaceController.java)进入[会话创建服务](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceSessionCreation.java)。先预约目标，再在数据库事务外准备目录，最后把放置、会话和可选首轮输入一起提交。

新分支沿用会话的环境和工作区模式。托管模式为分支分配独立目录；已有目录模式共用文件。Fork 把历史复制到新会话，不复制宿主文件。比较分支时，Agent 通过命令行读取固定版本材料，比较本身不改动工作树。

只有删除最后一个公开分支才同时移除会话。托管目录由后台任务核对归属后清理，已有目录不做物理删除。并发约束与检查顺序见[目录树与资源管理](directory-and-resources.md)。

## 执行与调度

[个人定时任务](schedules.md)按创建者身份向有权访问的空间提交，必须使用自己的 Agent 和环境。目标被删除时，清空目标并停用任务；失去成员资格时，停用任务但保留仍存在的目标。

[访问准入与事件撤权](access-and-revocation.md)说明何时核对当前成员资格、资产所有权和用户授权，以及失权如何影响已接纳的执行。表和外键见 [Studio 数据模型](data-model.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
