# L2 对象存储

对象存储域（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage)）把正式文件作为**不可变 Blob** 存入 S3，并管理图片媒体与派生视图，全程把二进制读写移出数据库事务。留在宿主机临时目录的文件不由本域管理。

```mermaid
---
title: 正式上传
---
flowchart TD
  Res["预约上传"] -->|PENDING| Put["客户端直传 S3"]
  Put --> Comp["提交完成请求<br>服务端核验内容"]
  Comp --> Ref["READY · 已绑定 Blob"]
  Res -->|复用本人的有效上传| Ref
```

## 正式 Blob 生命周期与去重

- **引用计数与内容去重**：`storage_blob.ref_count` 是正式 Blob 存活的唯一权威——大于 0 表示可用，归零即进入异步墓碑清理且永不复活。正引用行按 `(sha256, size_bytes)` 去重复用底层对象；去重只省存储空间，访问权限仍按各自的会话或画布持有边独立校验。
- **引用变更的锁序**：同一事务可能改动多条存储行时，先取得业务行锁，再按 ID 升序一次锁定全部上传行，最后按 ID 升序一次锁定全部 Blob 行，之后才逐条增减引用。Blob 行使用 `for no key update`，与计数更新强度一致，不阻塞引用行的外键检查。业务行锁都在 Blob 行锁之前取得。
- **上传与取消（前缀 `/api/platform/storage`）**：
  - `POST /uploads`：预约上传，返回待上传状态（`PENDING` + 短期预签名 PUT）或已就绪状态（`READY` + `blobId`）；
  - `POST /uploads/{uploadId}/complete`：服务端核验实际字节数、SHA-256 与媒体探针后再绑定 Blob，不符返回 **`409 STORAGE_VERIFICATION`**；
  - `DELETE /uploads/{uploadId}`：逻辑删除本人的上传记录：事务内持久化清理请求，READY 上传同时释放上传引用，对象与行由后台回收。
- **同用户免重传（`reuseUploadId`）**：预约时锁住来源行。只有本人未过期、未进入清理的 `READY` 上传，且 Blob 仍有效、大小和哈希完全一致，才在同一短事务中登记新记录，直接返回 `READY`。否则按普通上传处理，不能仅凭哈希复用他人的文件。
- **文件访问与媒体派生**：消息用 `resource://files/<uuid>` 引用文件，下载与预览在校验持有关系后签发短期预签名 GET 地址。媒体探针（`ffprobe` / `ffmpeg` / `kk-studio-heif-probe`）识别真实 MIME 与 EXIF 校正尺寸，按 `720P` / `1080P` 缓存派生图；原图最后一条引用归零后，后台回收在该轮短事务内删除派生关系并逐个释放派生图引用，归零的派生图在后续轮次回收。
- **模型附件读取**：服务端在短事务中保留 Blob 引用，在事务外从 S3 读取，关闭流后在独立短事务中释放引用。整块读取要求正数的字节上限，声明大小或实际内容超限时拒绝。单次读取的 **30 秒**总时限覆盖 S3 请求与响应体读取，即使响应持续返回数据，到期也会中止读取并释放引用。
- **对象清理记录（`storage_object_cleanup`）**：`key` 为待删除的 S3 对象键（`varchar(512)`）；对象不可再绑定时先在同一短事务内登记带 `retirable_at`（预签名 PUT 到期后宽限默认 **30 分钟**，服务端硬写入截止后宽限默认 **5 分钟**）的墓碑行，后台按 `next_attempt_at` 幂等删除 S3 对象。`retirable_at` 之前保留墓碑并安排复查，以覆盖在途写入与时钟偏差；到期后再次删除成功且截止时间未被延长，才清除墓碑。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
