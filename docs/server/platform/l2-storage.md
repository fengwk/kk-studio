# L2 对象存储

[对象存储](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage)把正式文件作为不可变对象（Blob）存入 S3。上传记录是临时的，消息所在会话持有自己的 Blob 引用，因此取消上传不会删除会话已持有的文件。宿主机临时文件（Temp）按另一个生命周期保存，只有归档才成为会话持有的正式文件。

客户端预约成功后，还需要发送文件字节吗？看返回的上传状态：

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

`READY` 只表示上传已绑定 Blob，还没有把文件交给会话。以下路径以 `/api/platform/storage` 为前缀。完成或取消时，记录不存在或不属于当前用户都返回 `404`。

1. `POST /uploads` 提交 `filename`、`mediaType`、`sizeBytes` 和 `sha256`，图片还需声明缩放前和实际上传的宽高。

   `sizeBytes` 必须非空且不小于 0；声明 `image/*` 时必须大于 0 且不超过 100 MiB（104857600 字节），超出在签票前按参数错误拒绝，非 `image/*` 文件允许 0 字节和超过 100 MiB。

   返回 `201`：`PENDING` 附短期预签名 PUT，`READY` 附 `blobId`，无需再上传。上传号和 Blob 号用十进制字符串传输；二者都不是正式文件读取凭据。
2. 对 `PENDING`，客户端直传 S3 后调用 `POST /uploads/{uploadId}/complete`。Server 核对大小与 SHA-256，按探测能力处理媒体（见「媒体探测与非媒体回退」），再将核验通过的内容绑定为正式 Blob。有效的 `READY` 可重复完成，不重复增加引用。
3. `DELETE /uploads/{uploadId}` 取消上传。事务内锁行并登记清理请求，若为 `READY` 同时释放上传引用。成功或已请求但尚未认领时返回 `204`，不会重复释放；后台已认领时返回 `409 STORAGE_VERIFICATION`。

### 预约与签名的期限

[预约服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageUploadReservation.java)先提交上传行，再签发带校验和且只允许新建对象的 PUT。签名秒数取预约剩余毫秒向上取整到秒与系统签名上限的较小值。剩余时间不足或不能登记签名期限时返回 `409 STORAGE_VERIFICATION`。签发失败会尝试登记清理请求，保留原始错误。

**免重传与去重不同。** `reuseUploadId` 必须是规范的正十进制字符串，格式错误直接拒绝。提供有效格式的上传号时，Server 锁住来源记录，只复用本人未过期、未进入清理的 `READY` 上传，且 Blob 必须有效、大小和哈希相同。未命中就走普通上传。命中后仍核验图片声明，再在同一事务中增加引用并创建新上传记录。仅知道文件哈希不能取得他人的文件。

### 完成与清理互斥

[完成操作](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageUploadService.java)先取得上传操作锁，跨越事务外的 S3 校验、复制和短事务绑定，后台取得同一把锁才能认领清理。只有准入等待或锁竞争超时才按「上传忙」返回 `409 STORAGE_CONFLICT`（可稍后重试），连接、网络或 SQL 故障返回服务器错误而不是伪装成忙。完成时已过期、已请求或已认领清理，以及内容与声明不符，都返回 `409 STORAGE_VERIFICATION`。上传期限按创建时间和当前系统设置计算，不能只看预约时返回的到期时间。

### 上传操作锁与专用会话

上传操作锁使用 PostgreSQL 会话级 advisory lock（namespace `0x53544C4B`，第二个 int 由数字上传号的高低 32 位异或得到，不同上传号碰撞只导致额外串行），用于完成/暂存发布与后台清理互斥。调用方必须在任何业务事务或行锁之前取锁。实现约束如下：

- **专用物理会话与准入上限**：锁会话使用独立物理连接（自动提交，不开业务事务、不持行锁），绝不借用业务连接池，也不打印连接 URL 或凭据。最多同时打开 16 条锁会话（公平准入），避免持锁会话耗尽业务连接或无限堆积。
- **10 秒总预算**：阻塞取锁的总预算同时约束准入等待、建连和加锁 SQL。建连禁用驱动自带的后台登录超时线程，网络读写、`statement_timeout` 与 `lock_timeout` 都按剩余预算设置，其中 `lock_timeout` 略小于 `statement_timeout` 以预留返回锁超时错误的余量。
- **竞争与故障分开**：只有准入在预算内未等到（含等待中断），或加锁语句返回 SQLSTATE `55P03`（锁竞争超时）才映射为 `409 STORAGE_CONFLICT`（可稍后重试）。剩余预算耗尽、登录/网络/SQL 其他故障或取锁任务未按期完成，均作为服务器内部错误失败，不返回 `409` 或空锁。
- **非阻塞尝试取锁**：尝试取锁时，准入已满或锁被占用立即返回空（不等待）。拿到准入后的单次尝试预算取配置总预算与 1 秒的较小值；尝试失败会关闭已打开的会话并归还准入许可。
- **超时停等不等于会话退出**：取锁在独立任务中执行。调用方超时或被中断时不取消取锁任务，而是登记回调在任务返回句柄后立即关闭；线程被中断时恢复中断标志并报服务器内部错误。准入许可只在物理会话确认关闭后归还：关闭失败先强制中止连接并复核已关闭，仍无法确认则保留许可并报错，绝不突破 16 条上限。
- **释放幂等与 1 秒预算**：锁句柄的释放操作幂等。释放时先执行解锁 SQL（失败只记日志，随后关闭会话也会由数据库释放会话级锁），再关闭物理会话并归还许可；解锁与关闭共享 1 秒预算。调用方等待超时或被中断只记日志并返回，后台收尾与许可归还仍在会话确认关闭后完成。

### 媒体探测与非媒体回退

媒体探针（`ffprobe`、`ffmpeg`、`kk-studio-heif-probe`）核对上传图片的 MIME 和展示宽高，包括 JPEG 的 EXIF 方向。上传后生成的预览图供用户查看，生成失败不影响 `READY`。它不是模型输入。

探针只对 `0 < sizeBytes <= 100 MiB` 的对象执行。完成上传和服务端暂存内容发布在 HEAD/GET 长度与 SHA-256 核对后调用同一探针，规则如下：

- **超出探测尺寸**：不打开 S3 GET 流，直接返回 HEAD 元数据回退结果：`mediaType` 取 HEAD Content-Type（缺失或空白时为 `application/octet-stream`），宽、高、时长均为空。非 `image/*` 的 0 字节或超 100 MiB 文件因此按非媒体规则直接完成。
- **尺寸可探测时**：S3 GET 返回的对象长度必须与 HEAD 一致；随后流式落盘到探针临时目录（不超过 100 MiB，受探针操作超时与调用方截止时限中较早者约束）并运行媒体解析。只有媒体解析本身失败才回退为上述 HEAD 元数据结果，临时探测目录在结束后清理。
- **真实故障不走回退**：读取超时或中断原样向上抛出；对象长度与 HEAD 不符、落盘大小不符抛参数错误；读取或落盘 I/O 失败包装为未受检 I/O 异常抛出。以上失败都终止本次完成或发布，临时探测目录仍会清理。

## 图片如何进入模型请求

构造模型请求时，Server 看**消息资源是否带展示尺寸**，而不是看 Blob 是否有探针尺寸：

- **有展示尺寸**：直传图片的 `originalWidth`、`originalHeight` 记录缩放前尺寸，`storedWidth`、`storedHeight` 成为消息中的展示尺寸。模型直接使用上传字节，不按档位二次缩放，也不会恢复客户端未上传的原图。
- **无展示尺寸**：例如服务端暂存时没有声明尺寸的图片。按资源指定的档位处理，未指定时用系统默认值。`ORIGINAL` 或无需缩小的图片通过校验后使用源 Blob，不写派生关系。只有实际缩小时，才按源 Blob 和 `720P` 或 `1080P` 档位保存模型视图。

并发生成同一视图时，只有成功登记关系的事务为派生图增加引用，其余请求复用已有视图，各自释放暂存上传。两条路径都按实际选中的图片计算内联字符预算，重复引用也计入。

## 正式 Blob 生命周期与去重

- **签发**：消息使用 `resource://files/<fileToken>`。随机 UUID `fileToken` 是可转交的读取凭据，不是数字 Blob 号；`storage_file_grant` 只存令牌摘要与 Blob 号。在正式会话引用和消息写入的同一事务中签发。签发和解析均要求 Blob 仍有会话持有；最后一条会话引用移除时撤销该 Blob 的文件凭据，即使仍有其他种类的引用。凭据本身不延长文件保留期限。
- **访问**：登录后用 `fileToken` 访问 `GET /api/harness/files`（`download=true` 下载，默认内联），或向 `/api/harness/files/download-url` 或 `/api/harness/files/preview-url` 发 `POST` 取得短期预签名 GET。三者均以查询参数传 `fileToken`。持有有效凭据的登录用户无需加入原空间；未知或失效凭据返回 `404`。Server 流式读取在发送内容前再核对当前登录会话和凭据。不要把令牌当普通 ID 公开，也不能用 Blob 号、上传号或内容哈希代替。正引用 Blob 按 `(sha256, size_bytes)` 去重，共用底层对象不授予访问权。
- **读取**：Server 在短事务中保留引用，在事务外从 S3 读取，关闭流后在独立短事务中释放引用。整块读取要求正数的字节上限，声明大小或实际内容超限时拒绝。模型附件单次读取的 30 秒总时限覆盖请求和响应体，即使持续收到数据，到期也会中止并释放引用。
- **锁序**：先锁业务行，再按 ID 升序锁定全部上传行，最后按 ID 升序锁定全部 Blob 行，之后才逐条增减引用。Blob 使用 `for no key update`，不阻塞引用行的外键检查。
- **回收**：`storage_blob.ref_count` 归零后不可再引用。清扫按归零时间、Blob ID 的顺序从零引用部分索引选取候选，跳过仍有上传行的对象。后台回收源图时在短事务内删除派生关系并释放派生图引用；归零的派生图在后续轮次回收。

为防止在途写入重新留下孤立对象，Server 在对象不可再绑定的事务内将 S3 键记入 `storage_object_cleanup`。后台按 `next_attempt_at` 幂等删除，保留记录并复查至 `retirable_at`（预签名 PUT 到期后默认宽限 30 分钟，服务端写入硬截止后默认宽限 5 分钟）。到期后再次删除成功且截止时间未延长，才移除记录。

## 后台清理候选与部分索引

如果管理员在扫描后延长了上传有效期，后台还会删除吗？[上传清理服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageUploadExpiryService.java)以认领时的复核为准。

1. **扫描**：只读合并已过期、已请求清理、清理租约已到期三组候选，不加行锁，每轮最多 16 条。排序时间 `due_at`、过滤条件与部分索引见[上传表存储约束](data-model.md#storage_upload)。
2. **认领**：逐条尝试上传操作锁，忙则跳过。取锁后重读有效期设置和上传行。尚未开始清理且按新期限未过期的跳过；已请求或已认领的不会恢复可用，有效清理租约仍阻止接管。
3. **清理**：认领租约（默认 5 分钟）与登记对象键同事务。事务外删除临时对象及未采用的候选对象；若 `candidate_blob_id = blob_id`，该对象归正式 Blob 管理。
4. **收尾**：凭认领令牌在短事务内删除上传行。自然过期的 `READY` 此时才释放引用；显式取消已释放过，不再扣减。中途失败可在租约到期后重新认领。

验证并发行为时，对照[上传完成与清理竞争测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/storage/StorageUploadServiceIntegrationTest.java)和[会话引用测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/storage/SessionBlobRefManagerIntegrationTest.java)：同一会话多次引用相同 Blob 只占一行、计一次，不随上传取消而失效。

## 宿主 Temp 与会话归档

Daemon 将临时文件发布在工作目录下的 `.kk-studio/temp/<deploymentId>/<environmentId>/<managedEntryId>/<filename>`，按环境共享 2 GiB 配额，文件有效期 72 小时。`managedEntryId` 是宿主条目 UUID；Server 登记的 `temp_upload.id` 是数字回执号，不能用宿主 UUID 代替。回执绑定上传者、空间、环境、实际目录，以及已有 Session 与公开根 Thread，或创建请求键摘要；消息接纳时复核绑定，并记录实际消费的 Session 与根 Thread。上传成功不代表已归档，过期或被宿主清理后不能再从原位置下载。

归档入口为 `/api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive`。`GET` 查询 `{archived}`；`POST` 保存，已有归档直接返回 `{archived: true}`。

首次归档必须能访问该会话、获准读取来源，并且回执已被该会话消费。已有目录会话核对其目录；托管会话按消费回执的公开根 Thread 查实际目录，不使用空的会话 `cwd`。

| 首次归档失败原因 | 响应 |
| --- | --- |
| 环境或目录不匹配，回执已过期或不存在 | `404` |
| 空间不匹配或无权使用源环境 | `403 TEMP_RECEIPT_READ_FORBIDDEN` |
| 回执未由本会话消费 | `403 TEMP_ARCHIVE_SCOPE` |

Server 在事务外取回宿主原始字节并核验暂存，提交时复核权限、会话位置和回执，按 `(sessionId, receiptId)` 只写一条归档并保留正式 Blob 引用。`GET .../archive/download` 通过会话可见性和归档记录授权，不接收 Blob 号；成功归档后不再依赖 Daemon 在线或回执仍有效。需要长期保留时，在原文件过期前归档；没有归档且原文件已不可读时，应重新上传。

## 参考文档

- [Platform 数据模型](data-model.md)：上传声明、图片格式与像素限制、Blob 引用和模型视图约束

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
