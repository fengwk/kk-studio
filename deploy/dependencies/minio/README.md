# 开发栈 MinIO 依赖

本地、测试、可靠性、双节点和 E2E 五套 Compose 栈使用同一个 MinIO 镜像，仅用于开发和隔离验证。

## 镜像

`fengwk/minio@sha256:ea0a48a13c701cf2c4397b3a9c0fe9e10ed65b2f58f056bf07e2ce7308123535`
是 [fengwk/minio 社区源码构建](https://github.com/fengwk/minio)，不是官方发行镜像，许可为 `AGPL-3.0-or-later`。
[对应源码及 Dockerfile](https://github.com/fengwk/minio/tree/10d2f5bfeb6d3b0661a394a0017db67f44ad3c5d)
提供 server、`curl` 和 shell。

该 digest **仅 linux/amd64**，Compose 显式声明这个平台；ARM 宿主需要 amd64 模拟能力。

## 创建存储桶

空卷启动的 MinIO 没有存储桶，而 Studio 启动时要求桶已存在。各栈的一次性初始化服务用同一个镜像执行
[init-bucket.sh](init-bucket.sh)。`MINIO_ROOT_USER`、`MINIO_ROOT_PASSWORD` 和 `MINIO_BUCKET` 均不能为空。脚本向 `http://minio:9000/$MINIO_BUCKET` 发送签名 PUT，收到 `200` 或 `409 BucketAlreadyOwnedByYou` 即成功；复用已有桶时不会修改对象，也不会检查或修复匿名访问策略。
其它响应按 HTTP 状态与服务端错误码报错退出；连接超时 5 秒，总超时 30 秒。签名地区读取
`KK_STUDIO_STORAGE_S3_REGION`（默认 `us-east-1`），各栈传入与 Studio 相同的值。凭据只经 stdin 传给 `curl`，
不允许包含换行等控制字符。新桶默认私有，匿名请求会被拒绝。
