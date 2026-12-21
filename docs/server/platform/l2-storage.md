# L2 对象存储

对象存储域（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage)）负责管理所有大文件附件、图片媒体与派生视图，全程把二进制读写移出数据库事务。它严格分离两条路径：**存进 S3 的不可变正式 Blob**，以及**留在宿主机工作区、只登记元数据的 Temp 上传回执**。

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
- **上传与取消（前缀 `/api/platform/storage`）**：
  - `POST /uploads`：预约上传，返回待上传状态（`PENDING` + 短期预签名 PUT）或已就绪状态（`READY` + `blobId`）；
  - `POST /uploads/{uploadId}/complete`：服务端核验实际字节数、SHA-256 与媒体探针后再绑定 Blob，不符返回 **`409 STORAGE_VERIFICATION`**；
  - `DELETE /uploads/{uploadId}`：删除本人未消费或已过期的上传记录。
- **同用户免重传（`reuseUploadId`）**：预约时锁住来源行。只有本人未过期、未进入清理的 `READY` 上传，且 Blob 仍有效、大小和哈希完全一致，才在同一短事务中登记新记录，直接返回 `READY`。否则按普通上传处理，不能仅凭哈希复用他人的文件。
- **文件访问与媒体派生**：消息用 `resource://files/<uuid>` 引用文件，下载与预览在校验持有关系后签发短期预签名 GET 地址。媒体探针（`ffprobe` / `ffmpeg` / `kk-studio-heif-probe`）识别真实 MIME 与 EXIF 校正尺寸，按 `720P` / `1080P` 缓存派生图并随原图最后一条引用同事务清理。
- **模型附件读取**：服务端在短事务中保留 Blob 引用，在事务外从 S3 读取，关闭流后在独立短事务中释放引用。整块读取要求正数的字节上限，声明大小或实际内容超限时拒绝。单次读取的 **30 秒**总时限覆盖 S3 请求与响应体读取，即使响应持续返回数据，到期也会中止读取并释放引用。
- **对象清理记录（`storage_object_cleanup`）**：每个 S3 对象使用独立 UUID 键；释放时先登记带 `retirable_at`（预签名默认宽限 **30 分钟**、服务端写默认 **5 分钟**）的墓碑行，后台按 `next_attempt_at` 幂等删除 S3 对象。`retirable_at` 之前保留墓碑并安排复查，以覆盖在途写入与时钟偏差；到期后再次删除成功且截止时间未被延长，才清除墓碑。

## 宿主 Temp 上传回执

当用户或工具把文件直接传到目标 Environment 宿主机的受管临时目录时，系统只登记 L3 编排层的 `temp_upload` 元数据行，**不创建 Blob，也不写入 S3**：

- **一次性消费绑定**：由可信发布方登记上传者、空间、目标会话（或新建会话绑定摘要）、环境、工作目录与宿主过期时间；回合接纳事务核对一致后一次性消费，返回工作区相对路径 `.kk-studio/temp/{environmentId}/{managedEntryId}/{filename}`。
- **空间授权检查**：读取与归档权限校验当前空间成员与环境资格；L3 通过只读授权 SPI 调用平台空间授权。
- **宿主 Temp 数据传输**：L3 orchestration 实现 Temp 文件发布到宿主及归档传输；L3 管理上传回执、临时附件消费与归档元数据，不负责二进制流的节点间/宿主传输。归档成功后，平台在同一事务中为会话保留正式 Blob 引用，并将回执与 Blob 的对应关系写入 `temp_upload_archive`。

绑定现有会话的回执随 `harness_session` 级联删除；已消费和未消费回执均由过期扫描回收。`id` 同时是宿主管理文件 ID。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
