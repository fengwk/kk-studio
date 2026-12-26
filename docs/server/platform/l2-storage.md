# L2 对象存储

[对象存储](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage)把正式文件作为不可变对象（Blob）存入 S3。上传记录是临时的，消息所在会话持有自己的 Blob 引用，因此取消上传不会删除会话已持有的文件。宿主机临时目录里的文件不属于这里。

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

## 从预约到完成

以下路径以 `/api/platform/storage` 为前缀。完成或取消时，记录不存在或不属于当前用户都返回 `404`。

1. `POST /uploads` 提交 `filename`、`mediaType`、`sizeBytes` 和 `sha256`，图片还需声明缩放前和实际上传的宽高。返回 `201`：`PENDING` 附短期预签名 PUT，`READY` 附 `blobId`，无需再上传。
2. 对 `PENDING`，客户端直传 S3 后调用 `POST /uploads/{uploadId}/complete`。Server 核对大小与 SHA-256，探测媒体，再将核验通过的内容绑定为正式 Blob。有效的 `READY` 可重复完成，不重复增加引用。
3. `DELETE /uploads/{uploadId}` 返回 `204`。事务内登记清理请求，若为 `READY` 同时释放上传引用。后台删除不再需要的对象和记录。

**免重传与去重不同。** 提供 `reuseUploadId` 时，Server 锁住来源记录，只复用本人未过期、未进入清理的 `READY` 上传，且 Blob 必须有效、大小和哈希相同。未命中就走普通上传。命中后仍核验图片声明，再在同一事务中增加引用并创建新上传记录。仅知道文件哈希不能取得他人的文件。

**完成与清理互斥。** 完成操作先取得上传操作锁，跨越事务外的 S3 校验、复制和短事务绑定，后台取得同一把锁才能认领清理。等待锁超时返回 `409 STORAGE_CONFLICT`，可稍后重试。完成时已过期、已请求或已认领清理，以及内容与声明不符，都返回 `409 STORAGE_VERIFICATION`。上传期限按创建时间和当前系统设置计算，不能只看预约时返回的到期时间。

## 图片如何进入模型请求

媒体探针（`ffprobe`、`ffmpeg`、`kk-studio-heif-probe`）核对上传图片的 MIME 和展示宽高，包括 JPEG 的 EXIF 方向。上传后生成的预览图供用户查看，生成失败不影响 `READY`。它不是模型输入。

构造模型请求时，Server 看**消息资源是否带展示尺寸**，而不是看 Blob 是否有探针尺寸：

- **有展示尺寸**：直传图片的 `originalWidth`、`originalHeight` 记录缩放前尺寸，`storedWidth`、`storedHeight` 成为消息中的展示尺寸。模型直接使用上传字节，不按档位二次缩放，也不会恢复客户端未上传的原图。
- **无展示尺寸**：例如服务端暂存时没有声明尺寸的图片。按资源指定的档位处理，未指定时用系统默认值。`ORIGINAL` 或无需缩小的图片通过校验后使用源 Blob，不写派生关系。只有实际缩小时，才按源 Blob 和 `720P` 或 `1080P` 档位保存模型视图。

并发生成同一视图时，只有成功登记关系的事务为派生图增加引用，其余请求复用已有视图，各自释放暂存上传。两条路径都按实际选中的图片计算内联字符预算，重复引用也计入。

## 正式 Blob 生命周期与去重

- **访问**：消息用 `resource://files/<uuid>` 引用文件，下载与预览在校验会话持有关系后签发短期预签名 GET。正引用 Blob 按 `(sha256, size_bytes)` 去重，共用底层对象不授予访问权。
- **读取**：Server 在短事务中保留引用，在事务外从 S3 读取，关闭流后在独立短事务中释放引用。整块读取要求正数的字节上限，声明大小或实际内容超限时拒绝。模型附件单次读取的 30 秒总时限覆盖请求和响应体，即使持续收到数据，到期也会中止并释放引用。
- **锁序**：先锁业务行，再按 ID 升序锁定全部上传行，最后按 ID 升序锁定全部 Blob 行，之后才逐条增减引用。Blob 使用 `for no key update`，不阻塞引用行的外键检查。
- **回收**：`storage_blob.ref_count` 归零后不可再引用。后台回收源图时在短事务内删除派生关系并释放派生图引用；归零的派生图在后续轮次回收。

为防止在途写入重新留下孤立对象，Server 在对象不可再绑定的事务内将 S3 键记入 `storage_object_cleanup`。后台按 `next_attempt_at` 幂等删除，保留记录并复查至 `retirable_at`（预签名 PUT 到期后默认宽限 30 分钟，服务端写入硬截止后默认宽限 5 分钟）。到期后再次删除成功且截止时间未延长，才移除记录。

## 参考文档

- [Platform 数据模型](data-model.md)：上传声明、图片格式与像素限制、Blob 引用和模型视图约束

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
