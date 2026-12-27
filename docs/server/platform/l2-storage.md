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

1. `POST /uploads` 提交 `filename`、`mediaType`、`sizeBytes` 和 `sha256`，图片还需声明缩放前和实际上传的宽高。`sizeBytes` 必须非空且不小于 0；声明 `image/*` 时必须大于 0 且不超过 100 MiB（104857600 字节），超出在签票前按参数错误拒绝，非 `image/*` 文件允许 0 字节和超过 100 MiB。返回 `201`：`PENDING` 附短期预签名 PUT，`READY` 附 `blobId`，无需再上传。
2. 对 `PENDING`，客户端直传 S3 后调用 `POST /uploads/{uploadId}/complete`。Server 核对大小与 SHA-256，按探测能力处理媒体（见「媒体探测与非媒体回退」），再将核验通过的内容绑定为正式 Blob。有效的 `READY` 可重复完成，不重复增加引用。
3. `DELETE /uploads/{uploadId}` 返回 `204`。事务内登记清理请求，若为 `READY` 同时释放上传引用。后台删除不再需要的对象和记录。

**免重传与去重不同。** 提供 `reuseUploadId` 时，Server 锁住来源记录，只复用本人未过期、未进入清理的 `READY` 上传，且 Blob 必须有效、大小和哈希相同。未命中就走普通上传。命中后仍核验图片声明，再在同一事务中增加引用并创建新上传记录。仅知道文件哈希不能取得他人的文件。

**完成与清理互斥。** 完成操作先取得上传操作锁，跨越事务外的 S3 校验、复制和短事务绑定，后台取得同一把锁才能认领清理。只有准入等待或锁竞争超时才按「上传忙」返回 `409 STORAGE_CONFLICT`（可稍后重试），连接、网络或 SQL 故障返回服务器错误而不是伪装成忙。完成时已过期、已请求或已认领清理，以及内容与声明不符，都返回 `409 STORAGE_VERIFICATION`。上传期限按创建时间和当前系统设置计算，不能只看预约时返回的到期时间。

### 上传操作锁与专用会话

上传操作锁使用 PostgreSQL 会话级 advisory lock（namespace `0x53544C4B`，双 int 键由 UUID 高低位异或折叠，不同 UUID 碰撞只导致额外串行），用于完成/暂存发布与后台清理互斥。调用方必须在任何业务事务或行锁之前取锁。实现约束如下：

- **专用物理连接与准入上限**：使用独立 `DriverManager` 物理会话（autocommit，不开业务事务、不持行锁，绝不借用业务 Hikari 连接池），连接信息取自 `JdbcConnectionDetails` 且不打印 URL 或凭据。打开物理连接前由公平信号量限制最多 16 条并发锁会话（`DEFAULT_MAX_CONCURRENT_CONNECTIONS`）。
- **10 秒总预算覆盖完整取锁 I/O**：阻塞 `acquire` 的预算 `UPLOAD_LOCK_ACQUIRE_TIMEOUT`（10 秒）同时约束准入等待、登录建连和加锁 SQL。建连 URL 追加 `loginTimeout=0`（不让驱动另起登录超时线程遗留后台建连）以及按剩余时间换算的 `connectTimeout`、`socketTimeout`（剩余毫秒向上取整秒）、`sslResponseTimeout` 和 `gssResponseTimeout`（剩余毫秒）。会话建立后设置 `setNetworkTimeout` 为剩余毫秒，并在同一语句设置会话级 `statement_timeout`（剩余毫秒）与 `lock_timeout`（剩余毫秒减去 `min(50, 剩余毫秒/10)`，预留返回锁超时错误的余量）。
- **竞争与基础设施失败分开**：只有两种结果映射为 `409 STORAGE_CONFLICT`：阻塞准入在预算内未拿到许可（含等待中断），或阻塞 `pg_advisory_lock` 语句返回 SQLSTATE `55P03`（`lock_timeout` 锁竞争）。剩余预算耗尽、`remainingMillis` 到期、登录/网络/SQL 其他错误或 `tryAcquire` 加锁 I/O 未在期限内完成，均抛 `IllegalStateException`，不当作锁竞争返回 `null` 或 `409`。
- **非阻塞 `tryAcquire`**：准入许可已满立即返回 `null`；拿到许可后执行 `pg_try_advisory_lock`，返回 `false`（锁被占用）时释放会话并返回 `null`。单次尝试的总预算上限为 `min(acquireTimeout, 1 秒)`（即最多 1 秒）。
- **停止等待不等于会话退出**：取锁在虚拟线程中执行，调用方按剩余预算等待结果。调用方超时或被中断时**不取消取锁任务**，而是登记迟到回调，在任务返回句柄后立即关闭它；线程被中断时恢复中断标志并抛 `IllegalStateException`。准入许可只在物理会话确认关闭后归还：关闭失败时执行 `connection.abort()` 并复核 `isClosed()`，仍无法确认关闭则保留许可并抛 `IllegalStateException`，绝不让新连接在旧会话未退出前突破 16 条上限。
- **释放句柄**：`Handle.close()` 用 `AtomicBoolean` 保证幂等。在虚拟线程中先执行 `pg_advisory_unlock`（失败仅记日志，随后关闭会话也会由数据库释放会话级锁）再关闭物理会话并归还许可；解锁与关闭共享 1 秒预算。`close()` 最多等待这 1 秒，超时或被中断只记日志并返回，后台清理与许可归还在物理会话关闭后才完成。

### 媒体探测与非媒体回退

媒体探针（`ffprobe`、`ffmpeg`、`kk-studio-heif-probe`）核对上传图片的 MIME 和展示宽高，包括 JPEG 的 EXIF 方向。上传后生成的预览图供用户查看，生成失败不影响 `READY`。它不是模型输入。

探针能力范围由 `supportsSize` 判定：`0 < sizeBytes <= 100 MiB`。完成上传和服务端暂存内容发布在 HEAD/GET 长度与 SHA-256 核对后调用同一探针，规则如下：

- **超出探测尺寸**：在打开 S3 GET 流之前直接返回 HEAD 元数据回退结果（`mediaType` 取 HEAD Content-Type，缺失或空白时为 `application/octet-stream`，宽、高和时长均为空），不发起对象下载。非 `image/*` 的 0 字节或超 100 MiB 文件因此按非媒体规则直接完成。
- **尺寸可探测时**：S3 GET 返回的对象长度必须与 HEAD 一致；随后流式落盘到探针临时目录（受 100 MiB 上限和截止时间约束）并运行媒体解析。只有 `probeFile` 阶段的解析失败才回退为上述 HEAD 元数据结果。
- **真实故障不吞成成功**：`StorageReadTimeoutException`、`StorageReadInterruptedException` 原样抛出；对象长度不符、落盘或大小校验失败抛 `IllegalArgumentException`；读取或落盘的 `IOException` 包装为 `UncheckedIOException` 抛出。以上失败都会终止本次完成或发布，不走非媒体回退。临时探测目录在 `finally` 中递归清理。

## 图片如何进入模型请求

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

## 后台清理候选与部分索引

`listCleanupCandidateIds` 只读列出本轮可清理候选（不写入、不加行锁）：把三条互斥分支各自按 `limit` 预取后 `UNION ALL`，再按 `(due_at, id)` 全局升序排列并取前 `limit` 条。三条分支各配一个部分索引：

| 分支与排序键 `due_at` | 过滤条件 | 部分索引 |
| --- | --- | --- |
| 到期未清理上传，`due_at = created_at` | `cleanup_lease_token IS NULL` 且 `cleanup_requested_at IS NULL` 且 `created_at <= expiryCutoff` | `idx_storage_upload_cleanup_expiry (created_at, id)`，条件 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NULL` |
| 显式请求清理，`due_at = cleanup_requested_at` | `cleanup_lease_token IS NULL` 且 `cleanup_requested_at IS NOT NULL` | `idx_storage_upload_cleanup_requested (cleanup_requested_at, id)`，条件 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NOT NULL` |
| 清理租约已到期可重试，`due_at = coalesce(cleanup_requested_at, created_at)` | `cleanup_lease_token IS NOT NULL` 且 `cleanup_lease_until <= now` | `idx_storage_upload_cleanup_retry (cleanup_lease_until)`，条件 `cleanup_lease_token IS NOT NULL` |

`expiryCutoff` 按同一上传有效期快照换算为 `now - TTL`。候选列表只是快照；调用方必须持有该 upload 的上传操作锁并重新 `claimById` 认领清理租约后再处理，绝不据旧快照直接删除。

## 参考文档

- [Platform 数据模型](data-model.md)：上传声明、图片格式与像素限制、Blob 引用和模型视图约束

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
