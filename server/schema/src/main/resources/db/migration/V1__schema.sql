-- kk-studio PostgreSQL baseline schema for Flyway V1.
-- Business IDs are application-allocated positive BIGINTs; timestamps use millisecond precision timestamptz(3).
-- Tables are grouped by owning module; blob content lives only in object storage.

-- 1. Shared foundation: global blob storage

create table storage_blob (
    id           bigint          primary key check (id > 0),
    sha256       char(64)        not null,
    size_bytes   bigint          not null,
    media_type   varchar(256)    not null,
    width        integer,
    height       integer,
    duration_ms  bigint,
    ref_count    bigint          not null,
    created_at   timestamptz(3)  not null default current_timestamp,
    updated_at   timestamptz(3)  not null default current_timestamp,
    constraint ck_storage_blob_sha256 check (sha256 ~ '^[0-9a-f]{64}$'),
    constraint ck_storage_blob_size_nonneg check (size_bytes >= 0),
    constraint ck_storage_blob_media_type_nonblank check (btrim(media_type) <> ''),
    constraint ck_storage_blob_dimensions_pair check ((width is null) = (height is null)),
    constraint ck_storage_blob_dimensions_positive check (
        width is null or (width > 0 and height > 0)
    ),
    constraint ck_storage_blob_duration_positive check (duration_ms is null or duration_ms > 0),
    constraint ck_storage_blob_ref_count_nonnegative check (ref_count >= 0)
);

create unique index uk_storage_blob_positive_hash
    on storage_blob (sha256, size_bytes)
    where ref_count > 0;
create index idx_storage_blob_deleting
    on storage_blob (updated_at, id)
    where ref_count = 0;

comment on table storage_blob is '全局去重文件与引用计数';
comment on column storage_blob.id is '正式不可变 Blob 标识（同时作 S3 对象键基础）';
comment on column storage_blob.sha256 is '内容 SHA-256 摘要';
comment on column storage_blob.size_bytes is '字节大小';
comment on column storage_blob.media_type is '媒体探针判定的 MIME 类型；不读取正文时采用对象元数据';
comment on column storage_blob.width is 'EXIF 校正后的图片/视频宽';
comment on column storage_blob.height is 'EXIF 校正后的图片/视频高';
comment on column storage_blob.duration_ms is '音视频时长（毫秒）';
comment on column storage_blob.ref_count is '存活引用计数（归零即进入墓碑回收且永不复活）';
comment on column storage_blob.created_at is '创建时间';
comment on column storage_blob.updated_at is '最近引用变更时间';
comment on index idx_storage_blob_deleting is '按引用归零时间和 ID 选取清扫候选，仍被上传行引用的对象等待上传清理';
comment on index uk_storage_blob_positive_hash is '内容去重：每个 (sha256, size_bytes) 至多一行正引用 Blob；零引用行不占用该键，新的内容引用不受阻挡';

create table storage_file_grant (
    token_hash      char(64)        primary key check (token_hash ~ '^[0-9a-f]{64}$'),
    blob_id         bigint          not null references storage_blob (id) on delete cascade,
    created_at      timestamptz(3)  not null default current_timestamp
);

create index idx_storage_file_grant_blob on storage_file_grant (blob_id);
comment on table storage_file_grant is '正式文件读取凭据，授权本身不延长文件保留期限';
comment on column storage_file_grant.token_hash is '随机文件令牌规范文本的 SHA-256 摘要';
comment on column storage_file_grant.blob_id is '授权读取的正式 Blob';
comment on column storage_file_grant.created_at is '首次签发时间';

create table storage_upload (
    id                        bigint          primary key check (id > 0),
    owner_user_id             bigint check (owner_user_id > 0),
    candidate_blob_id         bigint          not null check (candidate_blob_id > 0),
    blob_id                   bigint check (blob_id > 0),
    filename                  varchar(512)    not null,
    declared_media_type       varchar(256)    not null,
    declared_size_bytes       bigint          not null,
    declared_sha256           char(64)        not null,
    original_width            integer,
    original_height           integer,
    stored_width              integer,
    stored_height             integer,
    presigned_put_expires_at  timestamptz(3),
    cleanup_requested_at      timestamptz(3),
    cleanup_lease_token       uuid,
    cleanup_lease_until       timestamptz(3),
    created_at                timestamptz(3)  not null default current_timestamp,
    updated_at                timestamptz(3)  not null default current_timestamp,
    constraint uk_storage_upload_candidate unique (candidate_blob_id),
    constraint ck_storage_upload_filename_nonblank check (btrim(filename) <> ''),
    constraint ck_storage_upload_media_type_nonblank check (btrim(declared_media_type) <> ''),
    constraint ck_storage_upload_size_nonneg check (declared_size_bytes >= 0),
    constraint ck_storage_upload_sha256 check (declared_sha256 ~ '^[0-9a-f]{64}$'),
    constraint ck_storage_upload_image_metadata check (
        (original_width is null and original_height is null
            and stored_width is null and stored_height is null)
        or (original_width is not null and original_height is not null
            and stored_width is not null and stored_height is not null
            and declared_media_type in (
                'image/jpeg', 'image/png', 'image/webp', 'image/gif', 'image/heic', 'image/heif'
            )
            and original_width > 0 and original_height > 0
            and stored_width > 0 and stored_height > 0)
    ),
    constraint ck_storage_upload_cleanup_pair check (
        (cleanup_lease_token is null) = (cleanup_lease_until is null)
    ),
    constraint fk_storage_upload_blob foreign key (blob_id)
        references storage_blob (id) on delete restrict
);

create index idx_storage_upload_cleanup_expiry
    on storage_upload (created_at, id)
    where cleanup_lease_token is null and cleanup_requested_at is null;
create index idx_storage_upload_cleanup_requested
    on storage_upload (cleanup_requested_at, id)
    where cleanup_lease_token is null and cleanup_requested_at is not null;
create index idx_storage_upload_cleanup_retry
    on storage_upload (cleanup_lease_until)
    where cleanup_lease_token is not null;
create index idx_storage_upload_blob on storage_upload (blob_id) where blob_id is not null;

comment on table storage_upload is '持有 Blob 引用的上传流程';
comment on column storage_upload.id is '上传预约唯一标识';
comment on column storage_upload.owner_user_id is '预约人账号 ID；服务端发起的上传为空';
comment on column storage_upload.candidate_blob_id is '无外键：预分配 Blob 标识，完成上传时才创建对应记录';
comment on column storage_upload.blob_id is '核验完成后绑定的正式 Blob ID';
comment on column storage_upload.filename is '原始文件名';
comment on column storage_upload.declared_media_type is '声明的 MIME 类型';
comment on column storage_upload.declared_size_bytes is '声明的字节数';
comment on column storage_upload.declared_sha256 is '声明的内容 SHA-256';
comment on column storage_upload.original_width is '预约时声明的缩放前图片宽度（像素）';
comment on column storage_upload.original_height is '预约时声明的缩放前图片高度（像素）';
comment on column storage_upload.stored_width is '预约时声明的上传图片宽度（像素）';
comment on column storage_upload.stored_height is '预约时声明的上传图片高度（像素）';
comment on column storage_upload.presigned_put_expires_at is '预签名 PUT 过期时刻';
comment on column storage_upload.cleanup_requested_at is '请求清理上传的时间，包括主动取消和过期清理';
comment on column storage_upload.cleanup_lease_token is '后台清理认领令牌';
comment on column storage_upload.cleanup_lease_until is '清理租约到期时刻';
comment on column storage_upload.created_at is '创建时间';
comment on column storage_upload.updated_at is '最后更新时间';
comment on index uk_storage_upload_candidate is '每个上传预分配不同的候选 Blob 标识，待上传行不会争用同一个 Blob 标识';
comment on index idx_storage_upload_blob is '回收 Blob 时检查仍引用它的上传';
comment on index idx_storage_upload_cleanup_expiry is '按创建时间和 ID 读取达到现行 TTL 的未认领上传';
comment on index idx_storage_upload_cleanup_requested is '按清理请求时间和 ID 读取显式请求清理的未认领上传';
comment on index idx_storage_upload_cleanup_retry is '按租约到期时间筛选可重试的已认领上传';

create table storage_image_model_view (
    source_blob_id   bigint          not null check (source_blob_id > 0),
    image_tier       varchar(16)     not null,
    view_blob_id     bigint          not null check (view_blob_id > 0),
    original_width   integer         not null,
    original_height  integer         not null,
    display_width    integer         not null,
    display_height   integer         not null,
    created_at       timestamptz(3)  not null default current_timestamp,
    constraint pk_storage_image_model_view primary key (source_blob_id, image_tier),
    constraint ck_storage_image_model_view_tier check (image_tier in ('720P', '1080P')),
    constraint ck_storage_image_model_view_dimensions check (
        original_width > 0 and original_height > 0 and display_width > 0 and display_height > 0
    ),
    constraint ck_storage_image_model_view_distinct_blobs check (source_blob_id <> view_blob_id),
    constraint fk_storage_image_model_view_source foreign key (source_blob_id)
        references storage_blob (id) on delete restrict,
    constraint fk_storage_image_model_view_blob foreign key (view_blob_id)
        references storage_blob (id) on delete restrict
);

create index idx_storage_image_model_view_blob on storage_image_model_view (view_blob_id);

comment on table storage_image_model_view is '模型图片档位派生视图；原图零引用回收时删除关系并释放派生图引用';
comment on column storage_image_model_view.source_blob_id is '原图 Blob ID';
comment on column storage_image_model_view.image_tier is '派生档位（如 `720P` / `1080P`）';
comment on column storage_image_model_view.view_blob_id is '派生缩放图 Blob ID';
comment on column storage_image_model_view.original_width is '原图宽';
comment on column storage_image_model_view.original_height is '原图高';
comment on column storage_image_model_view.display_width is '派生图展示宽';
comment on column storage_image_model_view.display_height is '派生图展示高';
comment on column storage_image_model_view.created_at is '创建时间';
comment on index idx_storage_image_model_view_blob is '外键检查派生图 Blob 是否仍被视图关系引用';

create table storage_object_cleanup (
    key              varchar(512)    not null,
    next_attempt_at  timestamptz(3)  not null,
    retirable_at     timestamptz(3)  not null,
    created_at       timestamptz(3)  not null default current_timestamp,
    updated_at       timestamptz(3)  not null default current_timestamp,
    constraint pk_storage_object_cleanup primary key (key),
    constraint ck_storage_object_cleanup_key_nonblank check (btrim(key) <> '')
);

create index idx_storage_object_cleanup_due
    on storage_object_cleanup (next_attempt_at, key);

comment on table storage_object_cleanup is '对象存储清理墓碑，覆盖截止时间之前的迟到写入，截止后确认删除成功才移除。';
comment on column storage_object_cleanup.key is '待删除的 S3 对象键';
comment on column storage_object_cleanup.next_attempt_at is '下一次重试删除时刻';
comment on column storage_object_cleanup.retirable_at is '可能仍有在途写入的截止时间。此前也可删除 S3 对象，但必须保留清理记录，截止后再次确认删除';
comment on column storage_object_cleanup.created_at is '创建时间';
comment on column storage_object_cleanup.updated_at is '最后更新时间';
comment on index idx_storage_object_cleanup_due is '存储维护墓碑扫描：按 next_attempt_at 顺序读取到期对象键';

-- 2. Platform kernel storage: accounts, environments, Harness protocol and session blobs

-- One ordered epoch per revocation. Admissions read the watermark without incrementing it.
create sequence studio_authorization_epoch cache 1;

create table snowflake_id_worker (
    worker_id   smallint primary key check (worker_id between 0 and 255),
    owner_token uuid,
    until_ms    bigint not null default 0 check (until_ms >= 0),
    created_at  timestamptz(3) not null default current_timestamp,
    updated_at  timestamptz(3) not null default current_timestamp
);

insert into snowflake_id_worker (worker_id) select generate_series(0, 255);

comment on table snowflake_id_worker is 'Snowflake 发号资格：预置 256 个槽位，认领和续期由 Server 在事务中完成';
comment on column snowflake_id_worker.worker_id is '无外键：Snowflake 发号槽位的固定编号（0–255），不是集群节点引用';
comment on column snowflake_id_worker.created_at is '槽位初始化时间';
comment on column snowflake_id_worker.updated_at is '槽位创建或最近一次成功认领、续期的时间';
comment on column snowflake_id_worker.owner_token is '当前认领代次的随机 UUID，初始为空';
comment on column snowflake_id_worker.until_ms is '发号时间窗的排他上界（Unix 毫秒），也是该槽下任最早可用毫秒';

create table studio_user (
    id                   bigint          primary key check (id > 0),
    username             varchar(32)     not null unique,
    password_hash        varchar(256)    not null,
    role                 varchar(16)     not null,
    disabled_at          timestamptz(3),
    reenabled_at         timestamptz(3),
    authorization_epoch  bigint          not null default 0 check (authorization_epoch >= 0),
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    constraint ck_studio_user_username check (username ~ '^[a-z0-9][a-z0-9._-]{0,31}$'),
    constraint ck_studio_user_role check (role in ('ADMIN', 'USER'))
);

comment on table studio_user is '账号凭据与授权状态';
comment on column studio_user.id is '用户账号唯一标识';
comment on column studio_user.username is '规范小写登录名';
comment on column studio_user.password_hash is '加密后的口令哈希';
comment on column studio_user.role is '系统角色：`ADMIN` 或 `USER`';
comment on column studio_user.disabled_at is '停用时间（非空表示停用）';
comment on column studio_user.reenabled_at is '最近一次从停用变为启用的时间，取数据库语句时间并截断到毫秒，仅用于判断排期触发点';
comment on column studio_user.authorization_epoch is '最近一次从启用变为停用时分配的序号。恢复、重复停用和其他资料修改均保持原值';
comment on column studio_user.created_at is '创建时间';
comment on column studio_user.updated_at is '最近修改时间';

alter table storage_upload
    add constraint fk_storage_upload_owner foreign key (owner_user_id)
        references studio_user (id) on delete restrict;

create table login_session (
    token_hash  char(64)        primary key check (token_hash ~ '^[0-9a-f]{64}$'),
    user_id     bigint          not null references studio_user (id) on delete restrict check (user_id > 0),
    expires_at  timestamptz(3)  not null,
    created_at  timestamptz(3)  not null default current_timestamp
);

create index idx_login_session_user on login_session (user_id);

comment on table login_session is '账号登录令牌会话';
comment on column login_session.token_hash is '会话令牌 SHA-256 小写十六进制摘要，不保存明文令牌';
comment on column login_session.user_id is '所属账号 ID';
comment on column login_session.expires_at is '会话过期时刻（默认 30 天）';
comment on column login_session.created_at is '登录时间';
comment on index idx_login_session_user is '按所属账号查找会话';

create table environment (
    id                       bigint          primary key check (id > 0),
    owner_user_id            bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    name                     varchar(64)     not null,
    name_key                 text            generated always as (lower(btrim(normalize(name, NFKC)))) stored,
    description              varchar(512),
    relay_only               boolean         not null default false,
    registration_token_hash  char(64),
    config                   jsonb           not null,
    bind_code_hash           char(64),
    bind_code_expires_at     timestamptz(3),
    deleted_at               timestamptz(3),
    version                  bigint          not null default 0,
    created_at               timestamptz(3)  not null default current_timestamp,
    updated_at               timestamptz(3)  not null default current_timestamp,
    constraint uk_environment_owner_id unique (owner_user_id, id),
    constraint ck_environment_name_key check (name_key <> ''),
    constraint ck_environment_deleted_credentials check (
        deleted_at is null or (registration_token_hash is null and bind_code_hash is null)
    ),
    constraint uk_environment_registration_token_hash unique (registration_token_hash),
    constraint ck_environment_name check (
        name !~ '^[[:space:]]'
        and name !~ '[[:space:]]$'
        and char_length(name) > 0
        and position('/' in name) = 0
    ),
    constraint ck_environment_description check (
        description is null or btrim(description) <> ''
    ),
    constraint ck_environment_registration_token_hash check (
        registration_token_hash ~ '^[0-9a-f]{64}$'
    ),
    constraint ck_environment_version_nonneg check (version >= 0),
    constraint ck_environment_config_object check (
        jsonb_typeof(config) = 'object'
    ),
    constraint ck_environment_bind_code_pair check (
        (bind_code_hash is null) = (bind_code_expires_at is null)
    ),
    constraint ck_environment_bind_code_hash check (bind_code_hash ~ '^[0-9a-f]{64}$')
);

create unique index uk_environment_owner_name
    on environment (owner_user_id, name_key)
    where deleted_at is null;
create index idx_environment_updated
    on environment (owner_user_id, updated_at, id);

comment on table environment is '个人 Environment 卡片：ID 稳定，活跃卡片名称键在所有者内唯一；存在历史引用时软删除并清空凭据';
comment on column environment.id is 'Environment 的全局唯一 ID（服务端生成，永不变更）';
comment on column environment.owner_user_id is '环境所有者的账号 ID';
comment on column environment.name is 'Environment 显示名（非空、无首尾空白、不含斜杠、不超过 64 字符）';
comment on column environment.name_key is '名称经 NFKC 规范化、去首尾空白并转为小写的唯一键';
comment on column environment.description is '卡片备注（最多 512 字符），保存后立即影响展示，不依赖 Daemon READY';
comment on column environment.relay_only is '仅 Environment 所有者允许 P2P 连接；其他用户只能通过 relay';
comment on column environment.registration_token_hash is 'Daemon 握手准入注册凭证的 SHA-256（小写十六进制）；仅在绑定码兑换成功时返回新令牌明文，不落库';
comment on column environment.config is '该卡片的完整 Daemon 配置（JSON object）；Studio 数据库是唯一权威';
comment on column environment.bind_code_hash is '一次性绑定码的 SHA-256；与 bind_code_expires_at 成对出现，重新签发时替换，兑换成功或软删除时清空';
comment on column environment.bind_code_expires_at is '绑定 code 的数据库时间失效点（有效期 30 分钟）';
comment on column environment.deleted_at is '软删除时间；为空表示活跃卡片。仍被其他记录引用或仍有待执行任务要求该环境时改为软删除，并释放名称唯一约束';
comment on column environment.version is 'CAS 乐观锁版本：非负，从 0 开始，每次显式更新 +1；同时是完整配置快照版本';
comment on column environment.created_at is '创建时间（毫秒精度）';
comment on column environment.updated_at is '最后更新时间（毫秒精度），应用侧维护';

create table environment_connection (
    environment_id                     bigint          primary key check (environment_id > 0),
    cluster_node_id                    uuid            not null,
    lease_token                        uuid            not null,
    daemon_instance_id                 uuid            not null,
    route_generation                   uuid            not null,
    daemon_public_key                  bytea           not null check (octet_length(daemon_public_key) = 32),
    status                             varchar(32)     not null,
    ready_metadata                     jsonb,
    enabled_capabilities               jsonb,
    capability_configuration_problems  jsonb           not null default '[]'::jsonb,
    recent_events                      jsonb           not null default '[]'::jsonb,
    last_seen_at                       timestamptz(3)  not null,
    lease_until                        timestamptz(3)  not null,
    owner_authorization_epoch          bigint          not null default 0 check (owner_authorization_epoch >= 0),
    created_at                         timestamptz(3)  not null default current_timestamp,
    updated_at                         timestamptz(3)  not null default current_timestamp,
    constraint fk_environment_connection_environment foreign key (environment_id)
        references environment (id) on delete cascade,
    constraint ck_environment_connection_status check (
        status in ('CONNECTING', 'READY')
    ),
    constraint ck_environment_connection_ready_metadata check (
        ready_metadata is null or jsonb_typeof(ready_metadata) = 'object'
    ),
    constraint ck_environment_connection_enabled_capabilities check (
        enabled_capabilities is null or jsonb_typeof(enabled_capabilities) = 'array'
    ),
    constraint ck_environment_connection_capability_configuration_problems check (
        jsonb_typeof(capability_configuration_problems) = 'array'
    ),
    constraint ck_environment_connection_recent_events check (
        jsonb_typeof(recent_events) = 'array'
    ),
    constraint ck_environment_connection_lease check (
        lease_until > last_seen_at
    )
);

create index idx_environment_connection_lease_until
    on environment_connection (lease_until);
create index idx_environment_connection_cluster_node
    on environment_connection (cluster_node_id);

comment on table environment_connection is 'Environment 的 daemon 连接租约：每个 Environment 由持有租约的节点独占路由（fencing 见 lease_token）';
comment on column environment_connection.environment_id is 'Environment 的全局唯一 ID（PK，FK cascade）';
comment on column environment_connection.cluster_node_id is '无外键：读取时连接 cluster_node 校验节点租约；当前持有连接路由的节点 ID';
comment on column environment_connection.lease_token is '当前路由租约代币 UUID（每次接管/重绑生成新 token，fence 旧持有者）';
comment on column environment_connection.daemon_instance_id is '无外键：Daemon 进程不存储于 PostgreSQL；连接对应的进程实例 ID，重启时更换';
comment on column environment_connection.route_generation is '每次接受注册生成的新路由 UUID；与 daemon_instance_id 和 Noise 握手公钥原子登记';
comment on column environment_connection.daemon_public_key is 'Daemon 握手公钥，固定 32 字节';
comment on column environment_connection.status is '路由状态：CONNECTING / READY';
comment on column environment_connection.ready_metadata is '最近一次被接受的 READY 宿主 metadata（daemonVersion + hostInfo JSON object）；断线或重新 CONNECTING 时保留，从未 READY 时为 null';
comment on column environment_connection.enabled_capabilities is '当前连接的已协商能力名数组；null 表示尚无有效选择，空数组表示已明确选择零项';
comment on column environment_connection.capability_configuration_problems is '当前 READY 连接的去敏能力配置失败数组；非 READY 连接为空数组';
comment on column environment_connection.recent_events is '最近 200 条连接运维事件（JSON array，元素只有时间、级别、类型与去敏消息）；不保存 stdout、凭据或签名地址';
comment on column environment_connection.last_seen_at is '最后活跃时间（毫秒精度）';
comment on column environment_connection.lease_until is '租约到期时间（毫秒精度），必须晚于 last_seen_at';
comment on column environment_connection.owner_authorization_epoch is '准入时冻结的归属账号授权代次；与当前账号值不同则租约失效';
comment on column environment_connection.created_at is '创建时间（毫秒精度）';
comment on column environment_connection.updated_at is '最后更新时间（毫秒精度），应用侧维护';

create table cluster_node (
    id            uuid            primary key,
    internal_url  varchar(512)    not null,
    lease_until   timestamptz(3)  not null,
    created_at    timestamptz(3)  not null default current_timestamp,
    updated_at    timestamptz(3)  not null default current_timestamp,
    constraint ck_cluster_node_lease check (
        lease_until > updated_at
    )
);

create index idx_cluster_node_lease_until
    on cluster_node (lease_until, id);

comment on table cluster_node is 'App 节点内部 IDE 路由注册表：节点可达 HTTPS origin 与心跳租约，只承载控制元数据，不保存环境存活字节';
comment on column cluster_node.id is '节点实例 UUID（PK），与 environment_connection.cluster_node_id 对应';
comment on column cluster_node.internal_url is '该节点对外可达的 HTTPS origin，仅用于内部单跳转发';
comment on column cluster_node.lease_until is '注册租约到期时间（毫秒精度），过期节点的路由不被选中';
comment on column cluster_node.created_at is '创建时间（毫秒精度）';
comment on column cluster_node.updated_at is '最后更新时间（毫秒精度），注册和心跳时维护';

create table system_setting (
    id              bigint          primary key,
    config          jsonb           not null,
    version         bigint          not null default 0,
    created_at      timestamptz(3)  not null default current_timestamp,
    updated_at      timestamptz(3)  not null default current_timestamp,
    constraint ck_system_setting_id check (id = 1),
    constraint ck_system_setting_config_object check (jsonb_typeof(config) = 'object'),
    constraint ck_system_setting_version_nonneg check (version >= 0)
);

comment on table system_setting is '全局 system settings 单行聚合（id=1）：config 为强类型 canonical JSON，version 为 CAS 乐观锁版本';
comment on column system_setting.id is '单行固定主键（`1`）';
comment on column system_setting.config is '全局设置载荷（网络出站白名单、图片档位、STUN 配置等）';
comment on column system_setting.version is '乐观锁版本号（CAS）';
comment on column system_setting.created_at is '创建时间';
comment on column system_setting.updated_at is '最近修改时间';

create table system_identity (
    id              bigint          primary key,
    deployment_id   uuid            not null default gen_random_uuid(),
    mux_static_key  bytea           not null,
    created_at      timestamptz(3)  not null default current_timestamp,
    constraint ck_system_identity_id check (id = 1),
    constraint ck_system_identity_key_bytes check (octet_length(mux_static_key) = 32)
);

comment on table system_identity is 'Studio 长期传输身份（单行 id=1）：独立初始化并持久持有，不受设置版本、设置重置或配置同步影响，绝不外泄';
comment on column system_identity.id is '单行固定主键（`1`）';
comment on column system_identity.deployment_id is '无外键：部署作用域，隔离不同部署的同号业务对象，不作凭据';
comment on column system_identity.mux_static_key is 'Server 32 字节 X25519 静态私钥（仅内部读写）';
comment on column system_identity.created_at is '身份首次写入时间（初始化后不再原地更新）';

insert into system_setting (id, config) values (
    1,
    '{
      "advanced":{"applicationEventHeartbeatIntervalMillis":20000,"applicationEventMaxBytes":2097152,"applicationEventQueueCapacity":512,"applicationEventSendTimeoutMillis":10000,"modelDispatchBusyFallbackDelayMillis":1000,"postgresqlWorkNotificationPollMillis":5000,"postgresqlWorkReconnectBackoffMillis":1000,"processorHeartbeatIntervalMillis":10000,"processorLeaseDurationMillis":30000,"threadResolveFailureDelayMillis":1000,"toolDispatchBusyFallbackDelayMillis":1000,"toolPreflightFailureDelayMillis":1000},
      "aiRuntime":{"compactionKeepRecentTokens":20000,"modelHttpRetryStatusCodes":[408,429,500,502,503,504],"retryBackoffStrategy":"EXPONENTIAL","retryBaseDelayMillis":2000,"retryMaxDelayMillis":60000,"retryMaxRetries":3,"subagentMaxConcurrency":10,"subagentMaxDepth":2,"subagentMaxTotalConcurrency":0,"jobWaitReminderMinutes":15},
      "environment":{"heartbeatTimeoutMillis":60000},
      "mux":{"daemonUdpPort":0,"stunUrls":["stun:stun.cloudflare.com:3478"]},
      "backendNetwork":{"allowedPrivateDestinations":"","noProxyHosts":"localhost,127.*,::1"},
      "storageMedia":{"mediaProcessTimeoutMillis":30000,"imageTier":"1080P","maxImagesPerRequest":20,"s3PresignDefaultExpiresSeconds":1800,"s3PresignMaxExpiresSeconds":3600,"thumbnailMaxDimension":512,"thumbnailQuality":80,"uploadExpiresSeconds":86400},
      "tool":{"maxOutputMib":16,"modelGatewayBusyRetryMillis":5000,"permission":{"shell":[{"action":"ask","pattern":"*"}],"edit":[{"action":"ask","pattern":"*"}],"write":[{"action":"ask","pattern":"*"}]},"toolGatewayOverloadRetryMillis":5000}
    }'::jsonb
);

create table harness_session (
    id          bigint          primary key check (id > 0),
    title       varchar(256)    not null,
    created_at  timestamptz(3)  not null default current_timestamp,
    updated_at  timestamptz(3)  not null default current_timestamp,
    constraint ck_harness_session_title check (
        btrim(title) <> ''
    )
);

comment on table harness_session is 'Session 聚合边界：组织一份 append-only Entry Tree，不拥有 Thread；记录自身身份、标题与创建及更新时间';
comment on column harness_session.id is 'Session 的全局唯一 ID（创建后不可变）';
comment on column harness_session.title is 'Session 显示名称：应用保证非空、单行且至多 256 个 Unicode 码点，并由应用生成默认名或手动重命名（check 只防御空白串）';
comment on column harness_session.created_at is 'Session 创建时间（毫秒精度，创建后不可变）';
comment on column harness_session.updated_at is '记录最后更新时间（毫秒精度）';

create table harness_entry (
    id                    bigint          primary key check (id > 0),
    session_id            bigint          not null check (session_id > 0),
    parent_entry_id       bigint check (parent_entry_id > 0),
    kind                  varchar(32)     not null,
    payload               jsonb           not null check (jsonb_typeof(payload) = 'object'),
    path_turn_count       integer         not null,
    path_tool_call_count  integer         not null,
    sequence              bigint          generated always as identity,
    created_at            timestamptz(3)  not null default current_timestamp,
    constraint uk_harness_entry_session_id unique (session_id, id),
    constraint fk_harness_entry_session foreign key (session_id)
        references harness_session (id) on delete restrict,
    -- 语句末检查：同一集合删除中移除引用双方
    constraint fk_harness_entry_parent foreign key (session_id, parent_entry_id)
        references harness_entry (session_id, id) on delete no action,
    constraint ck_harness_entry_control_identity check (
        kind not in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL')
        or payload ->> 'identity' is null
        or (jsonb_typeof(payload -> 'identity') = 'string'
            and payload ->> 'identity' ~ '^[1-9][0-9]*$'
            and pg_input_is_valid(payload ->> 'identity', 'bigint'))
    ),
    constraint ck_harness_entry_notification_job check (
        kind <> 'NOTIFICATION' or not (payload ? 'message') and coalesce(
            (payload ->> 'kind' = 'JOB_RESULT'
                and jsonb_typeof(payload -> 'job') = 'object'
                and not (payload ? 'waitReminder'))
            or (payload ->> 'kind' = 'JOB_WAIT_REMINDER'
                and not (payload ? 'job')
                and jsonb_typeof(payload -> 'waitReminder') = 'object'),
            false
        )
    ),
    constraint ck_harness_entry_kind check (
        kind in (
            'ROOT',
            'SYSTEM',
            'TURN_START',
            'MESSAGE',
            'MODEL_ATTEMPT_FAILURE',
            'NATIVE_COMPACTION',
            'CUSTOM_MESSAGE',
            'ASSISTANT_ERROR',
            'ASSISTANT_ABORTED',
            'COMPACTION_START',
            'COMPACTION_END',
            'COMPACTION',
            'TURN_END',
            'STOP',
            'NOTIFICATION',
            'SETTINGS',
            'NATIVE_LAUNCH',
            'NATIVE_TERMINAL'
        )
    ),
    constraint ck_harness_entry_parent_shape check (
        (kind = 'ROOT' and parent_entry_id is null)
        or (kind <> 'ROOT' and parent_entry_id is not null)
    ),
    constraint ck_harness_entry_parent_not_self check (
        parent_entry_id is null or parent_entry_id <> id
    ),
    constraint ck_harness_entry_path_counts_nonnegative check (
        path_turn_count >= 0 and path_tool_call_count >= 0
    )
);

create unique index uk_harness_entry_single_root
    on harness_entry (session_id)
    where kind = 'ROOT';
create index idx_harness_entry_parent
    on harness_entry (session_id, parent_entry_id);
create index idx_harness_entry_session_sequence
    on harness_entry (session_id, sequence);
create index idx_harness_entry_control_authorization
    on harness_entry (((payload ->> 'identity')::bigint))
    where kind in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL') and payload ->> 'identity' is not null;
create index idx_harness_entry_turn_end_start
    on harness_entry ((payload #>> '{turnStartEntryId}'), session_id)
    where kind = 'TURN_END';
create index idx_harness_entry_compaction_end_start
    on harness_entry ((payload #>> '{compactionStartEntryId}'), session_id)
    where kind = 'COMPACTION_END';

comment on table harness_entry is '不可变 Entry：append-only 树节点，ROOT 必须先于其他 Entry，parent 链必须连续且同 Session';
comment on column harness_entry.id is 'Entry 的全局唯一 ID';
comment on column harness_entry.session_id is '所属 Session';
comment on column harness_entry.parent_entry_id is '父 Entry；ROOT 为 null，其余必须非 null 且不能指向自身';
comment on column harness_entry.kind is 'Entry 类型（ROOT/SYSTEM/TURN_START/MESSAGE/MODEL_ATTEMPT_FAILURE/NATIVE_COMPACTION/CUSTOM_MESSAGE/ASSISTANT_ERROR/ASSISTANT_ABORTED/COMPACTION_START/COMPACTION_END/COMPACTION/NATIVE_LAUNCH/NATIVE_TERMINAL/TURN_END/STOP/NOTIFICATION/SETTINGS）';
comment on column harness_entry.payload is 'NOTIFICATION 只存结构化结果，JOB_RESULT 含 job 对象，JOB_WAIT_REMINDER 含 waitReminder 快照；按 kind 编码的不可变 JSON object；TURN_START、COMPACTION_START、NATIVE_LAUNCH 与 NATIVE_TERMINAL 的 identity 只保存 harness_control_authorization.control_id 引用字符串，不内嵌平台授权身份、提示词、模型配置或工具定义；TURN_START 另存真实模型回合的执行设置；COMPACTION_START 另存压缩协调的 mode/trigger/cut/子执行，COMPACTION_END 保存 compactionStartEntryId、outcome、continueModel、reason，两者均非模型回合；COMPACTION 摘要位于两者之间；NATIVE_LAUNCH 保存 settings、ownerThreadId 与 USER input；NATIVE_TERMINAL 保存 ownerThreadId、status、终止 error 与 unansweredInput，两者均非模型回合；MESSAGE 保存文本、思考、工具调用或工具结果；STOP 只保存停止原因与 ownerThreadId，原因限 USER_STOP/ACCESS_REVOKED，不开启或关闭 Turn';
comment on column harness_entry.path_turn_count is '物化路径聚合：从 ROOT 到本 Entry（含本 Entry）的 INPUT 与 CONTINUATION 回合起始数，供有界成本读取';
comment on column harness_entry.path_tool_call_count is '物化路径聚合：从 ROOT 到本 Entry（含本 Entry）的 ASSISTANT 消息工具调用数，供有界成本读取';
comment on column harness_entry.sequence is '数据库分配的追加序号：同一 Session 内严格递增且父先于子，只用于创建序读取与 keyset 分页';
comment on column harness_entry.created_at is 'Entry 创建时间（毫秒精度，不承担排序）';
comment on index uk_harness_entry_single_root is '每个 Session 至多一个 ROOT Entry';
comment on index idx_harness_entry_parent is 'parent 回溯与同 Session 树遍历索引';
comment on index idx_harness_entry_session_sequence is 'Session 内按创建顺序读取与 keyset 分页索引';
comment on index idx_harness_entry_control_authorization is '按控制授权快照 ID 引用定位执行起点与原生终止事实，与授权表控制目标主键联查';
comment on index idx_harness_entry_turn_end_start is '按 TURN_START 关联 TURN_END 结局';
comment on index idx_harness_entry_compaction_end_start is '按 COMPACTION_START 关联非 Turn 的 COMPACTION_END 结局';

create table harness_thread (
    id                       bigint          primary key check (id > 0),
    session_id               bigint          not null check (session_id > 0),
    parent_thread_id         bigint check (parent_thread_id > 0),
    head_entry_id            bigint          not null check (head_entry_id > 0),
    request_hash             char(64),
    name                     varchar(256)    not null,
    root_thread_id           bigint          not null check (root_thread_id > 0),
    yolo_enabled_by_user_id  bigint check (yolo_enabled_by_user_id > 0),
    kind                     varchar(24)     not null,
    max_output_tokens        integer,
    execution_control        varchar(16)     not null,
    input_through_sequence   bigint          not null default 0 check (input_through_sequence >= 0),
    next_command_sequence    bigint          not null check (next_command_sequence >= 1),
    version                  bigint          not null check (version >= 0),
    created_at               timestamptz(3)  not null default current_timestamp,
    updated_at               timestamptz(3)  not null default current_timestamp,
    constraint fk_harness_thread_session foreign key (session_id)
        references harness_session (id) on delete restrict,
    -- 语句末检查：同一集合删除中移除引用双方
    constraint fk_harness_thread_parent foreign key (parent_thread_id)
        references harness_thread (id) on delete no action,
    -- 语句末检查：同一集合删除中移除引用双方
    constraint fk_harness_thread_root foreign key (root_thread_id)
        references harness_thread (id) on delete no action,
    constraint fk_harness_thread_head foreign key (session_id, head_entry_id)
        references harness_entry (session_id, id) on delete restrict,
    -- 同 Session 复合引用目标：上层表用 (session_id, id) 把
    -- Thread 与 Session 一起冻结，无法配错 Session。
    constraint uk_harness_thread_session unique (session_id, id),
    constraint ck_harness_thread_parent_not_self check (
        parent_thread_id is null or parent_thread_id <> id
    ),
    constraint ck_harness_thread_child_yolo_off check (
        parent_thread_id is null or yolo_enabled_by_user_id is null
    ),
    constraint ck_harness_thread_kind check (
        kind in ('USER', 'SUBAGENT', 'COMPACTION')
    ),
    constraint ck_harness_thread_max_output_tokens check (
        (kind = 'COMPACTION') = (max_output_tokens is not null)
        and (max_output_tokens is null or max_output_tokens > 0)
    ),
    constraint ck_harness_thread_request_hash check (
        (kind = 'USER') = (request_hash is not null)
        and (request_hash is null or request_hash ~ '^[0-9a-f]{64}$')
    ),
    constraint ck_harness_thread_name check (
        btrim(name) <> ''
    ),
    constraint ck_harness_thread_execution_control check (
        execution_control in ('RUNNABLE', 'STOPPED')
    ),
    constraint ck_harness_thread_input_through check (
        input_through_sequence < next_command_sequence
    ),
    constraint fk_harness_thread_yolo_user foreign key (yolo_enabled_by_user_id)
        references studio_user (id) on delete restrict
);

create index idx_harness_thread_parent
    on harness_thread (parent_thread_id);
create index idx_harness_thread_session
    on harness_thread (session_id, created_at, id);
create index idx_harness_thread_root
    on harness_thread (root_thread_id);
create unique index uk_harness_thread_root_name
    on harness_thread (session_id, name)
    where parent_thread_id is null;

comment on table harness_thread is 'Thread：指向 head Entry 的游标状态机，version 随每次对外字段变化精确 +1；session_id 与 request_hash 创建后不可变，head 必须与 session 同 Session；parent_thread_id 记录不可变执行父关系，root_thread_id 记录不可变执行根，yolo_enabled_by_user_id 记录启用执行根 YOLO 的用户（null 表示关闭），kind 与 max_output_tokens 是创建时冻结的用途与输出上限（仅 COMPACTION 非空），execution_control 区分 RUNNABLE/STOPPED；input_through_sequence 记录已接纳的水位；(session_id, id) 唯一供同 Session 复合引用';
comment on column harness_thread.id is 'Thread 的全局唯一 ID';
comment on column harness_thread.session_id is '所属 Session（创建后不可变）';
comment on column harness_thread.parent_thread_id is '不可变父 Thread ID（无父/根 Thread 为 null，禁止指向自身）';
comment on column harness_thread.head_entry_id is '当前 head Entry（必须存在且属于 thread.session_id 的 Session）';
comment on column harness_thread.request_hash is 'USER Thread 初始创建请求的 64 位小写 SHA-256 身份键（创建后不可变，不对产品 DTO 暴露）；非 USER 为 null';
comment on column harness_thread.name is 'Thread 显示名称：应用保证非空、单行且至多 256 个 Unicode 码点，并由应用生成默认名或手动重命名（check 只防御空白串）';
comment on column harness_thread.root_thread_id is '不可变执行根 ID（根 Thread 指向自身），供树锁与整树读取';
comment on column harness_thread.yolo_enabled_by_user_id is '启用执行根 YOLO 的用户 ID；null 表示关闭，子 Thread 恒为 null，有效值取自执行根';
comment on column harness_thread.kind is '不可变 Thread 用途：USER / SUBAGENT / COMPACTION';
comment on column harness_thread.max_output_tokens is '不可变输出 token 上限；仅 COMPACTION Thread 非空且大于 0，其余 kind 必须为 null';
comment on column harness_thread.execution_control is '持久执行控制状态（RUNNABLE/STOPPED）';
comment on column harness_thread.input_through_sequence is '已被普通 INPUT 接纳或确定性拒绝的输入序号水位（>= 0，初值 0，< next_command_sequence）';
comment on column harness_thread.next_command_sequence is '下一条 Command 的 sequence（从 1 递增）';
comment on column harness_thread.version is '并发控制版本：任何对外字段变化必须 +1';
comment on column harness_thread.created_at is 'Thread 创建时间（毫秒精度）';
comment on column harness_thread.updated_at is 'Thread 最后更新时间（毫秒精度）';
comment on index idx_harness_thread_parent is 'parent 回溯与子 Thread 树遍历索引';
comment on index idx_harness_thread_session is 'listThreadsBySession 按 (session_id, created_at, id) 读取 Session 的 Thread 列表';
comment on index idx_harness_thread_root is '按执行根读取整棵执行树';
comment on index uk_harness_thread_root_name is '同一 Session 内执行根名称唯一（partial unique：仅约束 parent_thread_id is null 的根行）';

create table realtime_subscription (
    thread_id        bigint          not null check (thread_id > 0),
    cluster_node_id  uuid            not null,
    lease_until      timestamptz(3)  not null,
    created_at       timestamptz(3)  not null default current_timestamp,
    updated_at       timestamptz(3)  not null default current_timestamp,
    constraint pk_realtime_subscription primary key (thread_id, cluster_node_id),
    constraint fk_realtime_subscription_thread foreign key (thread_id)
        references harness_thread (id) on delete cascade
);

create index idx_realtime_subscription_node
    on realtime_subscription (cluster_node_id);
create index idx_realtime_subscription_lease_until
    on realtime_subscription (lease_until, thread_id, cluster_node_id);

comment on table realtime_subscription is '跨节点 realtime 订阅租约：按 (Thread, 节点实例) 唯一，随节点心跳续租，Thread 删除时级联清理';
comment on column realtime_subscription.thread_id is '被订阅的 Thread ID（复合 PK 前缀，FK cascade）';
comment on column realtime_subscription.cluster_node_id is '无外键：读取时连接 cluster_node 校验节点租约；订阅方节点 ID';
comment on column realtime_subscription.lease_until is '订阅租约到期时间（毫秒精度），每次节点心跳顺延一个节点租约时长';
comment on column realtime_subscription.created_at is '创建时间（毫秒精度）';
comment on column realtime_subscription.updated_at is '最后更新时间（毫秒精度），应用侧维护';
comment on index idx_realtime_subscription_node is '节点退出时按 cluster_node_id 清理本节点全部订阅';

create table harness_thread_command (
    thread_id             bigint          not null check (thread_id > 0),
    sequence              bigint          not null check (sequence > 0),
    kind                  varchar(32)     not null,
    submitted_by_user_id  bigint          references studio_user (id) on delete restrict check (submitted_by_user_id > 0),
    payload               jsonb           check (jsonb_typeof(payload) = 'object'),
    key_kind              varchar(24)     not null default 'EXTERNAL',
    idempotency_key       uuid            not null,
    request_hash          char(64)        not null,
    applied_entry_id      bigint check (applied_entry_id > 0),
    stop_request_id       uuid,
    cancelled_at          timestamptz(3),
    created_at            timestamptz(3)  not null default current_timestamp,
    updated_at            timestamptz(3)  not null default current_timestamp,
    primary key (thread_id, sequence),
    constraint ck_harness_thread_command_payload check (
        (applied_entry_id is null) = (payload is not null)
    ),
    constraint fk_harness_thread_command_thread foreign key (thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_thread_command_applied foreign key (applied_entry_id)
        references harness_entry (id) on delete restrict,
    constraint ck_harness_thread_command_key_kind check (
        key_kind in ('EXTERNAL', 'SUBAGENT_INPUT', 'JOB_RESULT', 'SCHEDULE', 'MERGE')
    ),
    constraint uk_harness_thread_command_idempotency unique (thread_id, key_kind, idempotency_key),
    constraint ck_harness_thread_command_control_identity check (
        payload ->> 'identity' is null
        or (jsonb_typeof(payload -> 'identity') = 'string'
            and payload ->> 'identity' ~ '^[1-9][0-9]*$'
            and pg_input_is_valid(payload ->> 'identity', 'bigint'))
    ),
    constraint ck_harness_thread_command_notification_job check (
        payload is null or kind <> 'NOTIFICATION' or not (payload ? 'message') and coalesce(
            (payload ->> 'kind' = 'JOB_RESULT'
                and jsonb_typeof(payload -> 'job') = 'object'
                and not (payload ? 'waitReminder'))
            or (payload ->> 'kind' = 'JOB_WAIT_REMINDER'
                and not (payload ? 'job')
                and jsonb_typeof(payload -> 'waitReminder') = 'object'),
            false
        )
    ),
    constraint ck_harness_thread_command_kind check (
        kind in (
            'USER_MESSAGE',
            'CUSTOM_MESSAGE',
            'NOTIFICATION'
        )
    ),
    constraint ck_harness_thread_command_request_hash check (
        request_hash ~ '^[0-9a-f]{64}$'
    ),
    constraint ck_harness_thread_command_cancel_pair check (
        (stop_request_id is null and cancelled_at is null)
        or (stop_request_id is not null and cancelled_at is not null)
    ),
    constraint ck_harness_thread_command_applied_cancelled check (
        applied_entry_id is null or cancelled_at is null
    )
);

create index idx_harness_thread_command_queued
    on harness_thread_command (thread_id, sequence)
    where applied_entry_id is null and cancelled_at is null;
create index idx_harness_thread_command_applied
    on harness_thread_command (applied_entry_id)
    where applied_entry_id is not null;
create index idx_harness_thread_command_stop_request
    on harness_thread_command (thread_id, stop_request_id, sequence)
    where stop_request_id is not null;
create index idx_harness_thread_command_control_authorization
    on harness_thread_command (((payload ->> 'identity')::bigint))
    where applied_entry_id is null and cancelled_at is null and payload ->> 'identity' is not null;

comment on table harness_thread_command is 'ThreadCommand：无代理主键，身份为 (thread_id, sequence)；QUEUED 只能推进为 APPLIED 或 CANCELLED，CANCELLED 必须 stop_request_id 与 cancelled_at 成对；APPLIED 清空 payload';
comment on column harness_thread_command.thread_id is '所属 Thread';
comment on column harness_thread_command.sequence is 'Thread 内单调递增序号（与身份一起构成主键）';
comment on column harness_thread_command.kind is 'Command payload 类型';
comment on column harness_thread_command.submitted_by_user_id is '用户提交者；纯内部命令可以为空';
comment on column harness_thread_command.payload is '排队中或已取消时为 JSON 对象，已应用时必须为空；identity 字段只保存 harness_control_authorization.control_id 引用字符串';
comment on column harness_thread_command.key_kind is '由服务端确定的幂等用途，外部请求不能指定内部用途';
comment on column harness_thread_command.idempotency_key is '同一 Thread 相同用途内唯一的幂等请求键';
comment on column harness_thread_command.request_hash is '客户端 raw 命令（含 ordered contents 与 uploadId）的 canonical SHA-256（64 小写 hex）；同 idempotencyKey 重放必须精确匹配';
comment on column harness_thread_command.applied_entry_id is 'APPLIED 时应用的 Entry；与 cancelled_at 互斥';
comment on column harness_thread_command.stop_request_id is '无外键：Stop 请求身份无独立数据表；CANCELLED 时取消它的 Stop stopRequestId（queued-only receipt 幂等键）；与 cancelled_at 成对';
comment on column harness_thread_command.cancelled_at is 'CANCELLED 时间';
comment on column harness_thread_command.created_at is 'Command 创建时间（毫秒精度）';
comment on column harness_thread_command.updated_at is '记录最后更新时间（毫秒精度）';
comment on index idx_harness_thread_command_queued is '按 sequence 升序读取 QUEUED Command（for update 锁序）';
comment on index idx_harness_thread_command_applied is '删除历史 Entry 时检查已应用 Command 的外键引用';
comment on index idx_harness_thread_command_stop_request is 'Stop 幂等键：(thread_id, stop_request_id) 按 sequence 升序汇总被该 stopRequestId 取消的 Command';
comment on index idx_harness_thread_command_control_authorization is '按控制授权 ID 引用定位仍在排队的 Command';

create table harness_control_authorization (
    control_id              bigint          primary key check (control_id > 0),
    session_id              bigint          not null check (session_id > 0),
    thread_id               bigint          not null check (thread_id > 0),
    actor_id                bigint          not null check (actor_id > 0),
    space_id                bigint          not null check (space_id > 0),
    agent_id                bigint          not null check (agent_id > 0),
    agent_owner_id          bigint          not null check (agent_owner_id > 0),
    driver_id               text            not null check (btrim(driver_id) <> ''),
    environment_id          bigint check (environment_id > 0),
    environment_owner_id    bigint check (environment_owner_id > 0),
    cwd                     text,
    delegation_path         bigint[]          not null,
    authorization_epoch     bigint          not null,
    created_at              timestamptz(3)  not null default current_timestamp,
    constraint fk_harness_control_authorization_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete cascade deferrable initially deferred,
    constraint fk_harness_control_authorization_actor foreign key (actor_id)
        references studio_user (id) on delete restrict,
    constraint fk_harness_control_authorization_agent_owner foreign key (agent_owner_id)
        references studio_user (id) on delete restrict,
    constraint fk_harness_control_authorization_env_owner foreign key (environment_owner_id)
        references studio_user (id) on delete restrict,
    constraint ck_harness_control_authorization_delegation_path check (
        case when array_ndims(delegation_path) > 1 then false
            else array_position(delegation_path, null) is null and 0 < all (delegation_path)
        end
    ),
    constraint ck_harness_control_authorization_placement check (
        (environment_id is null and environment_owner_id is null and cwd is null)
        or (environment_id is not null and environment_owner_id is not null and cwd is not null)
    )
);

create index idx_harness_control_authorization_thread
    on harness_control_authorization (session_id, thread_id);
create index idx_harness_control_authorization_actor
    on harness_control_authorization (actor_id, control_id);
create index idx_harness_control_authorization_agent
    on harness_control_authorization (agent_id);
create index idx_harness_control_authorization_agent_owner
    on harness_control_authorization (agent_owner_id);
create index idx_harness_control_authorization_delegation
    on harness_control_authorization using gin (delegation_path);
create index idx_harness_control_authorization_environment
    on harness_control_authorization (environment_id)
    where environment_id is not null;
create index idx_harness_control_authorization_space
    on harness_control_authorization (space_id);

comment on table harness_control_authorization is 'Platform 在接纳事务内一次写入的不可变执行控制授权快照：按现有控制目标 control_id 关联，锚定可证明的原生 (session_id, thread_id) 与真实账号；只存冻结授权与归属事实，不存运行状态、起止事件或接纳头，随锚定 Thread 删除级联清理';
comment on column harness_control_authorization.control_id is '无外键：现有控制目标 ID（Java TurnIdentity.controlId），作为控制授权快照主键一次性创建后不可变';
comment on column harness_control_authorization.session_id is '锚定原 Thread 所属 Session ID（与 thread_id 组成到 harness_thread(session_id,id) 的延迟外键，ON DELETE CASCADE）';
comment on column harness_control_authorization.thread_id is '锚定原 Thread ID；同根压缩子 Thread 可复用该控制授权，跨 Session 或不同执行根不得借用';
comment on column harness_control_authorization.actor_id is '冻结的发起操作人账号 ID（外键引用 studio_user），历史归属不随账号状态或 Thread 当前用户改写';
comment on column harness_control_authorization.space_id is '无外键：冻结的空间 ID；不随 Thread 当前空间配置改写';
comment on column harness_control_authorization.agent_id is '无外键：冻结的执行 Agent ID；资产可物理删除，不以强外键阻塞资产清理';
comment on column harness_control_authorization.agent_owner_id is '冻结的 Agent 所有者账号 ID（外键引用 studio_user）';
comment on column harness_control_authorization.driver_id is '无外键：冻结的 Driver 标识，非外部表引用';
comment on column harness_control_authorization.environment_id is '无外键：冻结的有效目标 Environment ID；环境可删除或软删，由撤销校验而非外键拦截';
comment on column harness_control_authorization.environment_owner_id is '冻结的环境所有者账号 ID（外键引用 studio_user）；与 environment_id 同时为空或同时非空';
comment on column harness_control_authorization.cwd is '冻结的有效工作目录；placement 三项同时为空或同时非空';
comment on column harness_control_authorization.delegation_path is '从根 Agent 到父 Agent 的不可变委派链 BIGINT 数组（不含当前执行 Agent）';
comment on column harness_control_authorization.authorization_epoch is '冻结授权时的授权代次，只用于原有时点授权核验';
comment on column harness_control_authorization.created_at is '控制授权快照写入时间（毫秒精度，创建后不可变）';
comment on index idx_harness_control_authorization_thread is '(session_id, thread_id) 外键前导索引，支撑锚定 Thread 深删级联与外键检查';
comment on index idx_harness_control_authorization_actor is '按 Actor 批量定位其控制目标快照，与 Entry/Command 引用索引联查';
comment on index idx_harness_control_authorization_agent is '按执行 Agent 撤权短名单索引';
comment on index idx_harness_control_authorization_agent_owner is '按 Agent 所有者账号撤权短名单索引';
comment on index idx_harness_control_authorization_delegation is '按委派链数组重叠撤权短名单 GIN 索引';
comment on index idx_harness_control_authorization_environment is '按目标 Environment 撤权短名单部分索引';
comment on index idx_harness_control_authorization_space is '按空间共享或成员撤权短名单索引';

create table harness_tool_invocation (
    id                   bigint          primary key check (id > 0),
    thread_id            bigint          not null check (thread_id > 0),
    turn_start_entry_id  bigint          not null check (turn_start_entry_id > 0),
    assistant_entry_id   bigint          not null check (assistant_entry_id > 0),
    task_child_thread_id bigint          check (task_child_thread_id > 0 and task_child_thread_id not in (id, thread_id)),
    call_index           integer         not null check (call_index >= 0),
    call                 jsonb           not null check (jsonb_typeof(call) = 'object'),
    binding              jsonb           check (binding is null or jsonb_typeof(binding) = 'object'),
    status               varchar(32)     not null,
    attempt              integer         not null check (attempt >= 0),
    approval             jsonb           check (approval is null or jsonb_typeof(approval) = 'object'),
    result               jsonb           check (result is null or jsonb_typeof(result) = 'object'),
    error                jsonb           check (error is null or jsonb_typeof(error) = 'object'),
    input_receipt        jsonb,
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    constraint fk_harness_tool_invocation_thread foreign key (thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_tool_invocation_turn_start foreign key (turn_start_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_harness_tool_invocation_assistant foreign key (assistant_entry_id)
        references harness_entry (id) on delete restrict,
    constraint uk_harness_tool_invocation_call_index unique (assistant_entry_id, call_index),
    constraint ck_harness_tool_invocation_status check (
        status in (
            'WAITING_APPROVAL',
            'WAITING_INPUT',
            'READY',
            'RUNNING',
            'SUCCEEDED',
            'FAILED',
            'CANCELLED',
            'UNKNOWN'
        )
    ),
    constraint ck_harness_tool_invocation_terminal_facts check (
        result is null or error is null
    ),
    constraint ck_harness_tool_input_receipt check (
        input_receipt is null or jsonb_typeof(input_receipt) = 'object'
    )
);

create index idx_harness_tool_invocation_thread
    on harness_tool_invocation (thread_id);
create index idx_harness_tool_invocation_turn_start
    on harness_tool_invocation (turn_start_entry_id);
create index idx_harness_tool_invocation_pending
    on harness_tool_invocation (created_at, id)
    where status in ('WAITING_APPROVAL', 'WAITING_INPUT');

comment on table harness_tool_invocation is 'ToolInvocation：一次 tool 调用的 durable 生命周期记录，按 (thread_id, turn_start_entry_id, assistant_entry_id, call_index) 对齐；WAITING_INPUT 等待人输入，batch apply 后行被物理删除';
comment on column harness_tool_invocation.id is 'ToolInvocation 的全局唯一 ID';
comment on column harness_tool_invocation.thread_id is '公共归属 ThreadId；执行前按当前 Agent 重新核对工具与子 Agent 权限，调用绑定记录当次调用事实，不依赖 ModelInvocation';
comment on column harness_tool_invocation.turn_start_entry_id is '公共归属 TurnStart；必须属于 thread_id 且是 assistant_entry_id 所在分支的 open turn';
comment on column harness_tool_invocation.task_child_thread_id is '无外键：新建子任务前预留的目标分支号，重放保持不变，其他调用为空';
comment on column harness_tool_invocation.assistant_entry_id is '携带对应 ToolCall 的 Assistant MESSAGE Entry，必须位于同一 Thread/Session 与 Turn 分支';
comment on column harness_tool_invocation.call_index is 'assistant 消息内 tool call 的下标（从 0 递增）';
comment on column harness_tool_invocation.call is '冻结的 ToolCall（JSON object）';
comment on column harness_tool_invocation.binding is '冻结的 tool binding（JSON object，仅在 immediate FAILED attempt=0 槽位可空）';
comment on column harness_tool_invocation.status is '生命周期状态（含 WAITING_APPROVAL 与 WAITING_INPUT）';
comment on column harness_tool_invocation.attempt is '已确认的 start 尝试次数（从 0 递增）';
comment on column harness_tool_invocation.approval is '审批记录（JSON object，可空）';
comment on column harness_tool_invocation.result is 'terminal 成功结果（JSON object，与 error 互斥）';
comment on column harness_tool_invocation.error is 'terminal 失败错误（JSON object，与 result 互斥）';
comment on column harness_tool_invocation.input_receipt is '交互回执（JSON object，可空）：submissionId/actorId/acceptedAt 的存在与终态关联由应用维护';
comment on column harness_tool_invocation.created_at is '创建时间（毫秒精度）';
comment on column harness_tool_invocation.updated_at is '最后更新时间（毫秒精度）';
comment on index idx_harness_tool_invocation_thread is '按 Thread 查找 ToolInvocation，并服务删除 Thread 时的外键检查';
comment on index idx_harness_tool_invocation_turn_start is '删除历史 Entry 时检查工具调用所属 TURN_START 的外键引用';
comment on index idx_harness_tool_invocation_pending is '待处理（审批与人工输入）统一按 (created_at, id) 稳定分页，不按状态拆成两次查询';

create table durable_work (
    target_kind              varchar(16)     not null,
    target_id                bigint          not null check (target_id > 0),
    available_at             timestamptz(3)  not null,
    wake_version             bigint          not null check (wake_version > 0),
    lease_token              uuid,
    lease_until              timestamptz(3),
    route_key                bigint check (route_key > 0),
    created_at               timestamptz(3)  not null default current_timestamp,
    updated_at               timestamptz(3)  not null default current_timestamp,
    primary key (target_kind, target_id),
    constraint ck_durable_work_target_kind check (
        target_kind ~ '^[A-Z][A-Z0-9_]{0,15}$'
    ),
    constraint ck_durable_work_lease_pair check (
        (lease_token is null) = (lease_until is null)
    )
);

create index idx_durable_work_available
    on durable_work (target_kind, available_at, target_id)
    where route_key is null;
create index idx_durable_work_route_available
    on durable_work (route_key, target_kind, available_at, target_id)
    where route_key is not null;

comment on table durable_work is 'Durable Work：一个调度 target 的 mailbox 状态；wake_version 递增防止旧 worker 完成时吞掉新的 wake';
comment on column durable_work.target_kind is '模块定义的 target 类型，1–16 个大写字母、数字或下划线，首字符为字母';
comment on column durable_work.target_id is '无外键：目标可属于不同业务表；与 target_kind 共同标识任务目标';
comment on column durable_work.available_at is '最早可被 claim 的时间（毫秒精度）';
comment on column durable_work.wake_version is 'wake 计数（从 1 递增）';
comment on column durable_work.lease_token is '当前 lease token UUID（与 lease_until 同时存在或同时缺失）';
comment on column durable_work.lease_until is '当前 lease 到期时间（毫秒精度）';
comment on column durable_work.route_key is '无外键：可选不透明 ID 路由键，含义由平台适配器决定；非空时仅可服务集合包含该路由键的节点可认领';
comment on column durable_work.created_at is '创建时间（毫秒精度）';
comment on column durable_work.updated_at is '最后更新时间（毫秒精度），应用侧维护';
comment on index idx_durable_work_available is '无路由键任务按类型和 (available_at, target_id) 选取认领候选';
comment on index idx_durable_work_route_available is '按路由键、类型和 (available_at, target_id) 选取认领候选，route_key 左前缀兼查路由键是否关联任务';

create table workspace_checkpoint (
    session_id          bigint          not null check (session_id > 0),
    turn_end_entry_id   bigint          not null check (turn_end_entry_id > 0),
    thread_id           bigint          not null check (thread_id > 0),
    environment_id      bigint check (environment_id > 0),
    daemon_instance_id  uuid,
    commit_id           varchar(64),
    unavailable_reason  varchar(64),
    created_at          timestamptz(3)  not null default current_timestamp,
    updated_at          timestamptz(3)  not null default current_timestamp,
    constraint pk_workspace_checkpoint primary key (turn_end_entry_id),
    constraint fk_workspace_checkpoint_entry foreign key (session_id, turn_end_entry_id)
        references harness_entry (session_id, id) on delete cascade,
    constraint fk_workspace_checkpoint_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete cascade,
    constraint ck_workspace_checkpoint_result check (
        (commit_id is null or unavailable_reason is null)
        and (commit_id is null or commit_id ~ '^([0-9a-f]{40}|[0-9a-f]{64})$')
        and (unavailable_reason is null or btrim(unavailable_reason) <> '')
        and (commit_id is not null or unavailable_reason is not null
             or (environment_id is not null and daemon_instance_id is not null))
    )
);

create index idx_workspace_checkpoint_thread
    on workspace_checkpoint (thread_id);

create unique index idx_workspace_checkpoint_pending_thread
    on workspace_checkpoint (thread_id)
    where commit_id is null and unavailable_reason is null;

comment on table workspace_checkpoint is '公开根真实 Turn 结束位置对应的托管文件版本；关联 Git commit 或明确的不可用原因，不为内部子任务单独打点';
comment on column workspace_checkpoint.session_id is '所属 Harness Session';
comment on column workspace_checkpoint.turn_end_entry_id is '对应真实公开 Turn 的 TURN_END Entry';
comment on column workspace_checkpoint.thread_id is '拥有该托管工作目录的公开根 Thread，用于捕获期间围栏同工作区新 Turn';
comment on column workspace_checkpoint.environment_id is '无外键：捕获时托管工作区所在 Environment ID；无放置 SPI 时可能为空';
comment on column workspace_checkpoint.daemon_instance_id is '无外键：回合闭合事务冻结的 READY Daemon 实例 ID；待捕获时非空，执行前复核未换路由';
comment on column workspace_checkpoint.commit_id is '无外键：HostWorkspace.snapshot 以 turn_end_entry_id 幂等返回的 Git commit ID；未成功捕获时为 null';
comment on column workspace_checkpoint.unavailable_reason is '无可靠检查点的稳定原因码；与 commit_id 互斥，二者皆空表示待捕获';
comment on column workspace_checkpoint.created_at is '检查点登记时间（毫秒精度）';
comment on column workspace_checkpoint.updated_at is '捕获结果或不可用原因落库时间（毫秒精度）';
comment on index idx_workspace_checkpoint_thread is '按公开根 Thread 查询检查点及支撑外键级联清理';
comment on index idx_workspace_checkpoint_pending_thread is '按公开根 Thread 快速判定仍有待捕获检查点，用于新受控 Turn 前围栏';

create table harness_job_wait (
    thread_id                    bigint         not null check (thread_id > 0),
    turn_start_entry_id          bigint         not null check (turn_start_entry_id > 0),
    control_id                   bigint         not null check (control_id > 0),
    started_at                   timestamptz(3) not null,
    created_at                   timestamptz(3) not null default current_timestamp,
    updated_at                   timestamptz(3) not null default current_timestamp,
    constraint pk_harness_job_wait primary key (thread_id),
    constraint fk_harness_job_wait_thread foreign key (thread_id)
        references harness_thread (id) on delete cascade
);
comment on table harness_job_wait is '当前或已检查的父 Thread 等待预约；不是 Thread 活动状态';
comment on column harness_job_wait.thread_id is '预约属主线程';
comment on column harness_job_wait.turn_start_entry_id is '无外键：进入等待时该线程刚关闭的回合入口，历史可被重写';
comment on column harness_job_wait.control_id is '无外键：进入等待时冻结的执行身份，仅用于与当前回合比较';
comment on column harness_job_wait.started_at is '实际进入等待的时间';
comment on column harness_job_wait.created_at is '首条预约记录创建时间';
comment on column harness_job_wait.updated_at is '预约记录最近更新时间';

create table harness_thread_join (
    invocation_id                bigint          primary key check (invocation_id > 0),
    parent_thread_id             bigint          not null check (parent_thread_id > 0),
    child_thread_id              bigint          not null check (child_thread_id > 0),
    source_command_sequence      bigint          not null check (source_command_sequence > 0),
    title                        varchar(200)    not null check (btrim(title) <> ''),
    tool_call_id                 varchar(256),
    delivery                     varchar(32)     not null,
    terminal_entry_id            bigint check (terminal_entry_id > 0),
    final_answer_entry_id        bigint check (final_answer_entry_id > 0),
    delivery_command_sequence    bigint,
    created_at                   timestamptz(3)  not null default current_timestamp,
    updated_at                   timestamptz(3)  not null default current_timestamp,
    constraint fk_harness_thread_join_child_thread foreign key (child_thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_thread_join_parent_thread foreign key (parent_thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_thread_join_source_command foreign key (child_thread_id, source_command_sequence)
        references harness_thread_command (thread_id, sequence) on delete restrict,
    constraint fk_harness_thread_join_terminal_entry foreign key (terminal_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_harness_thread_join_final_answer_entry foreign key (final_answer_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_harness_thread_join_delivery_command foreign key (parent_thread_id, delivery_command_sequence)
        references harness_thread_command (thread_id, sequence) on delete restrict,
    constraint ck_harness_thread_join_delivery_kind check (
        delivery in ('NOTIFY_PARENT', 'SETTLE_OWNER_TURN')
    ),
    constraint ck_harness_thread_join_parent_not_child check (
        parent_thread_id <> child_thread_id
    ),
    constraint ck_harness_thread_join_final_answer check (
        final_answer_entry_id is null or terminal_entry_id is not null
    ),
    constraint ck_harness_thread_join_delivery check (
        delivery_command_sequence is null
        or terminal_entry_id is not null
    )
);

create index idx_harness_thread_join_parent_pending
    on harness_thread_join (parent_thread_id)
    where terminal_entry_id is null;
create index idx_harness_thread_join_child_thread
    on harness_thread_join (child_thread_id);
create index idx_harness_thread_join_parent_thread
    on harness_thread_join (parent_thread_id);
create index idx_harness_thread_join_terminal_entry
    on harness_thread_join (terminal_entry_id)
    where terminal_entry_id is not null;
create index idx_harness_thread_join_final_answer_entry
    on harness_thread_join (final_answer_entry_id)
    where final_answer_entry_id is not null;

comment on table harness_thread_join is 'Thread Join 契约记录：以 invocation_id 为主键记录原子源 prompt 接受与 join 契约、子 Thread 终止边界、匹配的 terminal/final_answer Entry、以及交付给父 Thread 的命令序列；无独立状态枚举，无 prompt/report 冗余复制';
comment on column harness_thread_join.invocation_id is '无外键：子代理工具调用或压缩分支的发起身份 ID；Join 的全局唯一 ID（主键）';
comment on column harness_thread_join.parent_thread_id is '父 Thread ID';
comment on column harness_thread_join.child_thread_id is '目标子 Thread ID';
comment on column harness_thread_join.source_command_sequence is '子 Thread 接受源 prompt 的 command sequence';
comment on column harness_thread_join.title is '任务标题：规范化空白后非空，至多 200 字符';
comment on column harness_thread_join.tool_call_id is '无外键：模型生成的外部工具调用 ID，非工具发起时为空';
comment on column harness_thread_join.delivery is '结算后的交付方式：NOTIFY_PARENT 投递父通知；SETTLE_OWNER_TURN 冻结结果并唤醒父 Thread 的开放 Turn owner';
comment on column harness_thread_join.terminal_entry_id is '冻结的 terminal Entry ID（可空，非空表示 matched）';
comment on column harness_thread_join.final_answer_entry_id is '可空的最终回答 Entry ID（仅 terminal_entry_id 非空时可非空）';
comment on column harness_thread_join.delivery_command_sequence is '向父 Thread 投递结果 NOTIFICATION 的 command sequence（非空必须已 matched）';
comment on column harness_thread_join.created_at is '创建时间（毫秒精度）';
comment on column harness_thread_join.updated_at is '最后更新时间（毫秒精度）';
comment on index idx_harness_thread_join_parent_pending is '按父 Thread 或全局枚举尚未冻结终态的 Join，不扫描已完成历史';
comment on index idx_harness_thread_join_child_thread is '按子 Thread 检索 Join，并服务删除子 Thread 或源命令时的外键检查';
comment on index idx_harness_thread_join_parent_thread is '删除父 Thread 或投递命令时检查 Join 的外键引用';
comment on index idx_harness_thread_join_terminal_entry is '删除历史 Entry 时检查冻结终态 Entry 的外键引用';
comment on index idx_harness_thread_join_final_answer_entry is '删除历史 Entry 时检查最终回答 Entry 的外键引用';

create table harness_thread_stop_receipt (
    thread_id                  bigint          not null check (thread_id > 0),
    stop_request_id            uuid            not null,
    root_thread_id             bigint          not null check (root_thread_id > 0),
    root_stop_request_id       uuid            not null,
    stop_boundary_entry_id     bigint check (stop_boundary_entry_id > 0),
    cancel_reason              varchar(16)     not null,
    actor_id                   bigint check (actor_id > 0),
    control_id                 bigint check (control_id > 0),
    created_at                 timestamptz(3)  not null default current_timestamp,
    constraint pk_harness_thread_stop_receipt primary key (thread_id, stop_request_id),
    constraint fk_harness_thread_stop_receipt_thread foreign key (thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_thread_stop_receipt_boundary foreign key (stop_boundary_entry_id)
        references harness_entry (id) on delete restrict,
    constraint ck_harness_thread_stop_receipt_cancel_reason check (cancel_reason in ('USER', 'MODEL', 'OWNER_STOPPED', 'ACCESS_REVOKED')),
    constraint ck_harness_thread_stop_receipt_target_pair check ((actor_id is null) = (control_id is null)),
    constraint fk_harness_thread_stop_receipt_root_thread foreign key (root_thread_id)
        references harness_thread (id) on delete restrict
);

create index idx_harness_thread_stop_receipt_root_request
    on harness_thread_stop_receipt (root_thread_id, root_stop_request_id, thread_id);
create unique index uk_harness_thread_stop_receipt_boundary
    on harness_thread_stop_receipt (stop_boundary_entry_id)
    where stop_boundary_entry_id is not null;

comment on table harness_thread_stop_receipt is 'Stop 回执：一次 Stop 在单个 Thread 上留下的持久身份与停止边界；集合按 (root_thread_id, root_stop_request_id) 归组，被取消的输入从 command 表读取';
comment on column harness_thread_stop_receipt.thread_id is '所属 Thread';
comment on column harness_thread_stop_receipt.stop_request_id is '无外键：Stop 请求身份无独立数据表；本次 Stop 在该 Thread 上的请求 ID；目标 Thread 的回执与 root_stop_request_id 相等';
comment on column harness_thread_stop_receipt.root_thread_id is '本次 Stop 的目标 Thread，即停止子树的根';
comment on column harness_thread_stop_receipt.root_stop_request_id is '无外键：Stop 请求身份无独立数据表；本次 Stop 在目标 Thread 上收到的请求 ID';
comment on column harness_thread_stop_receipt.stop_boundary_entry_id is '本次 Stop 的停止边界 Entry：纯控制停止为 STOP Entry，在途 Turn 收尾为 STOPPED TURN_END；无自有边界时可空';
comment on column harness_thread_stop_receipt.cancel_reason is '该节点停止请求来源：USER/MODEL/OWNER_STOPPED/ACCESS_REVOKED；级联与撤权结果不唤醒';
comment on column harness_thread_stop_receipt.actor_id is '无外键：由调用方提供的停止主体，仅用于显式停止请求的重放校验';
comment on column harness_thread_stop_receipt.control_id is '无外键：停止目标可在控制授权持久化前取消；与 actor_id 成对保存原控制 ID';
comment on column harness_thread_stop_receipt.created_at is '回执创建时间（毫秒精度）';
comment on index idx_harness_thread_stop_receipt_root_request is '按 Stop 目标 Thread 和请求 ID 查找回执，按所属 Thread 排序';
comment on index uk_harness_thread_stop_receipt_boundary is '同一停止边界至多绑定一条回执并支持按边界点查与删除 Entry 外键检查';

create table harness_shell_job (
    id                        bigint           primary key check (id > 0),
    thread_id                 bigint           not null check (thread_id > 0),
    turn_start_entry_id       bigint           not null check (turn_start_entry_id > 0),
    environment_id            bigint           not null check (environment_id > 0),
    tool_call_id              varchar(256),
    title                     varchar(200)     not null,
    request                   jsonb            not null,
    status                    varchar(16)      not null,
    cancel_reason             varchar(16),
    result                    jsonb,
    delivery_command_sequence bigint,
    created_at                timestamptz(3)   not null default current_timestamp,
    updated_at                timestamptz(3)   not null default current_timestamp,
    started_at                timestamptz(3),
    ended_at                  timestamptz(3),
    deadline_at               timestamptz(3)   not null,
    constraint fk_harness_shell_job_thread foreign key (thread_id)
        references harness_thread (id) on delete cascade,
    constraint fk_harness_shell_job_turn foreign key (turn_start_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_harness_shell_job_environment foreign key (environment_id)
        references environment (id) on delete restrict,
    constraint ck_harness_shell_job_status check (status in ('READY', 'RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'UNKNOWN')),
    constraint ck_harness_shell_job_cancel_reason check (cancel_reason in ('USER', 'MODEL', 'OWNER_STOPPED', 'ACCESS_REVOKED')),
    constraint ck_harness_shell_job_title check (length(trim(title)) > 0),
    constraint ck_harness_shell_job_request check (jsonb_typeof(request) = 'object'),
    constraint ck_harness_shell_job_result check (result is null or jsonb_typeof(result) = 'object'),
    constraint ck_harness_shell_job_deadline check (deadline_at > created_at),
    constraint ck_harness_shell_job_started check (
        (status <> 'RUNNING' or started_at is not null)
        and (status <> 'READY' or started_at is null)
        and (status not in ('SUCCEEDED', 'FAILED', 'UNKNOWN') or started_at is not null)
    ),
    constraint ck_harness_shell_job_ended check ((status in ('READY', 'RUNNING')) = (ended_at is null)),
    constraint ck_harness_shell_job_delivery check (delivery_command_sequence is null or (delivery_command_sequence > 0 and ended_at is not null))
);
create index idx_harness_shell_job_thread
    on harness_shell_job (thread_id);
create index idx_harness_shell_job_turn
    on harness_shell_job (turn_start_entry_id);
create index idx_harness_shell_job_environment
    on harness_shell_job (environment_id);
create index idx_harness_shell_job_deadline
    on harness_shell_job (deadline_at, id) where status in ('READY', 'RUNNING');
create index idx_harness_shell_job_live_thread
    on harness_shell_job (thread_id, id) where status in ('READY', 'RUNNING');
create index idx_harness_shell_job_live_environment
    on harness_shell_job (environment_id) where status in ('READY', 'RUNNING');

comment on table harness_shell_job is '后台 shell 权威任务记录';
comment on column harness_shell_job.id is '任务身份；无外键：预分配的后台 shell 调用身份，也是退出记录身份';
comment on column harness_shell_job.thread_id is '所属 Thread';
comment on column harness_shell_job.turn_start_entry_id is '发起回合的 TURN_START Entry';
comment on column harness_shell_job.environment_id is '冻结的执行环境';
comment on column harness_shell_job.tool_call_id is '无外键：上游模型生成的工具调用身份';
comment on column harness_shell_job.title is '后台 shell 标题';
comment on column harness_shell_job.request is '冻结的执行请求';
comment on column harness_shell_job.status is '任务状态：READY/RUNNING/SUCCEEDED/FAILED/TIMED_OUT/CANCELLED/UNKNOWN';
comment on column harness_shell_job.cancel_reason is '首次取消原因：USER/MODEL/OWNER_STOPPED/ACCESS_REVOKED';
comment on column harness_shell_job.result is '有界执行结果';
comment on column harness_shell_job.delivery_command_sequence is '结果交付的命令序号';
comment on column harness_shell_job.created_at is '登记时间';
comment on column harness_shell_job.updated_at is '最近修改时间';
comment on column harness_shell_job.started_at is '执行开始时间';
comment on column harness_shell_job.ended_at is '首次终态时间';
comment on column harness_shell_job.deadline_at is '登记时冻结的截止时间；包含等待启动与运行时间';

create table harness_execution_exit (
    execution_id         bigint          primary key check (execution_id > 0),
    thread_id            bigint          not null check (thread_id > 0),
    turn_start_entry_id  bigint check (turn_start_entry_id > 0),
    invocation_id        bigint          not null check (invocation_id > 0),
    attempt              integer         not null check (attempt >= 1),
    owner_lease_token    uuid            not null,
    kind                 varchar(16)     not null,
    parent_execution_id  bigint check (parent_execution_id > 0),
    environment_id       bigint check (environment_id > 0),
    capability           varchar(128),
    status               varchar(32)     not null,
    confirmed_at         timestamptz(3),
    abandoned_at         timestamptz(3),
    access_revoked_at    timestamptz(3),
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    constraint fk_harness_execution_exit_thread foreign key (thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_harness_execution_exit_turn_start foreign key (turn_start_entry_id)
        references harness_entry (id) on delete restrict,
    -- 语句末检查：同一集合删除中移除引用双方
    constraint fk_harness_execution_exit_parent foreign key (parent_execution_id)
        references harness_execution_exit (execution_id) on delete no action,
    constraint ck_harness_execution_exit_kind check (
        kind in ('DRIVER', 'TOOL', 'LOCAL_EXECUTION', 'JOB', 'REMOTE')
    ),
    constraint ck_harness_execution_exit_status check (
        status in ('UNCONFIRMED', 'STUDIO_EXITED', 'OWNER_EXITED', 'REMOTE_ACKNOWLEDGED',
            'NOT_STARTED', 'ABANDONED')
    ),
    constraint ck_harness_execution_exit_scope check (
        (kind in ('DRIVER', 'TOOL') and parent_execution_id is null and environment_id is null)
        or (kind in ('LOCAL_EXECUTION', 'JOB') and parent_execution_id is null and environment_id is not null)
        or (kind = 'REMOTE' and parent_execution_id is not null
            and parent_execution_id <> execution_id and environment_id is not null)
    ),
    constraint ck_harness_execution_exit_capability check (
        capability is null or (kind in ('REMOTE', 'JOB') and capability ~ '^[a-z0-9]+([.-][a-z0-9]+)*$')
    ),
    constraint ck_harness_execution_exit_evidence check (
        case status
            when 'UNCONFIRMED' then confirmed_at is null and abandoned_at is null
            when 'ABANDONED' then confirmed_at is null and abandoned_at is not null
            else confirmed_at is not null
        end
        and (status not in ('STUDIO_EXITED', 'OWNER_EXITED') or kind in ('DRIVER', 'TOOL'))
        and (status <> 'REMOTE_ACKNOWLEDGED' or kind in ('LOCAL_EXECUTION', 'JOB', 'REMOTE'))
    ),
    constraint ck_harness_execution_exit_time check (
        (confirmed_at is null or confirmed_at >= created_at)
        and (abandoned_at is null or abandoned_at >= created_at)
        and (access_revoked_at is null or access_revoked_at >= created_at)
    ),
    constraint fk_harness_execution_exit_environment foreign key (environment_id)
        references environment (id) on delete restrict
);

create index idx_harness_execution_exit_thread_unconfirmed
    on harness_execution_exit (thread_id, created_at, execution_id)
    where status = 'UNCONFIRMED';
create index idx_harness_execution_exit_thread
    on harness_execution_exit (thread_id);
create index idx_harness_execution_exit_environment
    on harness_execution_exit (environment_id)
    where environment_id is not null;
create index idx_harness_execution_exit_turn_start
    on harness_execution_exit (turn_start_entry_id)
    where turn_start_entry_id is not null;
create index idx_harness_execution_exit_parent
    on harness_execution_exit (parent_execution_id)
    where parent_execution_id is not null;
create index idx_harness_execution_exit_invocation
    on harness_execution_exit (invocation_id, attempt);
create index idx_harness_execution_exit_unconfirmed_remote
    on harness_execution_exit (environment_id)
    where kind in ('LOCAL_EXECUTION', 'JOB', 'REMOTE') and status = 'UNCONFIRMED';
-- An abandoned remote generation may still be running and must lose its operation grant.
create index idx_harness_exit_revocation_environment on harness_execution_exit (environment_id)
    where kind = 'REMOTE' and status in ('UNCONFIRMED','ABANDONED') and access_revoked_at is null;

comment on table harness_execution_exit is '具体执行代次的退出证据。独立于逻辑 Invocation 生命周期，不以 Invocation 外键跟随逻辑删除';
comment on column harness_execution_exit.execution_id is '无外键：执行代次无独立数据表；这一具体执行代次的不可变身份';
comment on column harness_execution_exit.thread_id is '所属 Thread；按 Thread 查询，不依赖 open turn';
comment on column harness_execution_exit.turn_start_entry_id is '所属 TURN_START Entry；测试或可信未归属事实可空';
comment on column harness_execution_exit.invocation_id is '无外键：关联多态的逻辑 Driver 或 Tool 调用';
comment on column harness_execution_exit.attempt is '该 invocation 的具体执行代次，从 1 开始';
comment on column harness_execution_exit.owner_lease_token is '登记时持有的 Work lease token UUID';
comment on column harness_execution_exit.kind is 'DRIVER、TOOL、Local 原生执行受管范围 LOCAL_EXECUTION、后台 shell JOB 或跨环境 REMOTE';
comment on column harness_execution_exit.parent_execution_id is 'REMOTE 的父执行代次；调用方验证父范围与来源';
comment on column harness_execution_exit.environment_id is 'Daemon 受管执行所在 Environment ID；Studio 本地执行为空';
comment on column harness_execution_exit.capability is 'REMOTE 或 JOB 调用能力标识；其他执行为空';
comment on column harness_execution_exit.status is '退出证据：未确认、Studio 退出、本地所有者退出、远端 ACK、确定未启动，或用户显式放弃（ABANDONED 不代表物理退出）';
comment on column harness_execution_exit.confirmed_at is '真实退出证据确认时间（毫秒精度）；未确认或放弃时为空';
comment on column harness_execution_exit.abandoned_at is '用户显式放弃确认的时间（毫秒精度）；只有 ABANDONED 必填，后续真实确认保留';
comment on column harness_execution_exit.access_revoked_at is '访问资格撤销标记时间（毫秒精度）；与真实退出证据正交，不改变执行状态';
comment on column harness_execution_exit.created_at is '登记时间（毫秒精度）';
comment on column harness_execution_exit.updated_at is '记录最后更新时间（毫秒精度）';
comment on index idx_harness_execution_exit_thread_unconfirmed is '按 Thread 读取尚未确认退出的执行代次';
comment on index idx_harness_execution_exit_thread is 'Thread 深删按 thread_id 删除执行代次，并服务删除 Thread 时的外键检查';
comment on index idx_harness_execution_exit_environment is '删除 Environment 时检查执行代次的外键引用';
comment on index idx_harness_execution_exit_turn_start is '删除历史 Entry 时检查执行代次所属 TURN_START 的外键引用';
comment on index idx_harness_execution_exit_parent is '按父执行代次索引子操作并服务外键检查';
comment on index idx_harness_execution_exit_unconfirmed_remote is '按 Environment 读取尚未确认退出的 Daemon 受管执行代次';
comment on index idx_harness_exit_revocation_environment is '撤权时按 Environment 查询尚未标记撤权的未确认或已放弃 REMOTE 执行代次';

create table harness_env_operation_exit (
    authorization_epoch bigint not null default coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0),
    execution_id                bigint          not null check (execution_id > 0),
    kind                        varchar(8)      not null,
    source_execution_id         bigint          not null check (source_execution_id > 0),
    request_key                 uuid            not null,
    request_hash                char(64)        not null check (request_hash ~ '^[0-9a-f]{64}$'),
    control_id                     bigint          not null check (control_id > 0),
    copy_from_environment_id    bigint check (copy_from_environment_id > 0),
    receipt_environment_id      bigint          not null check (receipt_environment_id > 0),
    receipt_daemon_instance_id  uuid            not null,
    probe_until                 timestamptz(3)  not null,
    next_probe_at               timestamptz(3)  not null,
    probe_attempt               integer         not null default 0,
    outcome                     varchar(32),
    exit_code                   bigint,
    created_at                  timestamptz(3)  not null default current_timestamp,
    updated_at                  timestamptz(3)  not null default current_timestamp,
    constraint pk_harness_env_operation_exit primary key (execution_id),
    constraint uk_harness_env_operation_request unique (source_execution_id, request_key),
    constraint fk_harness_env_operation_exit_fact foreign key (execution_id)
        references harness_execution_exit (execution_id) on delete cascade,
    constraint ck_harness_env_operation_exit_kind check (
        (kind = 'EXEC' and copy_from_environment_id is null)
        or (kind = 'COPY' and copy_from_environment_id is not null
            and copy_from_environment_id <> receipt_environment_id)
    ),
    constraint ck_harness_env_operation_exit_outcome check (
        outcome is null or outcome = 'NOT_STARTED'
        or (kind = 'EXEC' and outcome in ('EXITED', 'TERMINATED'))
        or (kind = 'COPY' and outcome in ('COMPLETE', 'DESTINATION_EXISTS',
            'SIZE_MISMATCH', 'DIGEST_MISMATCH', 'FAILED'))
    ),
    constraint ck_harness_env_operation_exit_code check (
        exit_code is null or (kind = 'EXEC' and outcome is not null
            and outcome in ('EXITED', 'TERMINATED') and exit_code between 0 and 4294967295)
    ),
    constraint ck_harness_env_operation_exit_probe check (probe_attempt between 0 and 4),
    -- 语句末检查：源执行与级联操作在同一删除语句移除
    constraint fk_harness_env_operation_exit_source_execution foreign key (source_execution_id)
        references harness_execution_exit (execution_id) on delete no action,
    constraint fk_harness_env_operation_exit_copy_from_environment foreign key (copy_from_environment_id)
        references environment (id) on delete restrict,
    constraint fk_harness_env_operation_exit_receipt_environment foreign key (receipt_environment_id)
        references environment (id) on delete restrict
);

create index idx_harness_env_operation_exit_receipt_environment
    on harness_env_operation_exit (receipt_environment_id);
create index idx_harness_env_operation_exit_due
    on harness_env_operation_exit (receipt_environment_id, receipt_daemon_instance_id, next_probe_at, execution_id)
    where outcome is null;
create index idx_harness_env_operation_exit_copy_from
    on harness_env_operation_exit (copy_from_environment_id)
    where copy_from_environment_id is not null;

comment on column harness_env_operation_exit.authorization_epoch is '跨环境操作接纳时的授权序号，用于复核操作额外依赖的环境';
comment on table harness_env_operation_exit is '跨环境操作的冻结身份、目标回执及对账进度，退出结论与通用退出事实同事务提交';
comment on column harness_env_operation_exit.execution_id is '稳定操作 ID，与通用 REMOTE 退出事实共用主键';
comment on column harness_env_operation_exit.kind is '受管命令 EXEC 或文件发布 COPY';
comment on column harness_env_operation_exit.request_key is '发起宿主生成的请求键，已接纳请求重放仅核对原操作';
comment on column harness_env_operation_exit.request_hash is '规范请求内容摘要，用于拒绝同键不同参数';
comment on column harness_env_operation_exit.source_execution_id is '发起操作的原受管执行 ID，不从父退出事实推断';
comment on column harness_env_operation_exit.control_id is '无外键：源执行的控制目标 ID，跨回合保持不变，不是历史条目 ID';
comment on column harness_env_operation_exit.copy_from_environment_id is 'COPY 的文件来源 Environment；EXEC 为空';
comment on column harness_env_operation_exit.receipt_environment_id is '实际执行命令或发布文件的证据宿主 Environment';
comment on column harness_env_operation_exit.receipt_daemon_instance_id is '无外键：Daemon 实例不存储于 PostgreSQL；受理时所绑定的 Daemon 进程实例 UUID，连接代次变化不改写';
comment on column harness_env_operation_exit.probe_until is '目标证据的有界查询期限，不代表操作退出';
comment on column harness_env_operation_exit.next_probe_at is '下次查询的最早时间';
comment on column harness_env_operation_exit.probe_attempt is '有上限的查询退避级别';
comment on column harness_env_operation_exit.outcome is '能证实的终态；证据未取得时为空';
comment on column harness_env_operation_exit.exit_code is '存在时仅为原生进程真实退出码，无符号 32 位';
comment on column harness_env_operation_exit.created_at is '记录创建时间（毫秒精度）';
comment on column harness_env_operation_exit.updated_at is '记录最后更新时间（毫秒精度）';
comment on index idx_harness_env_operation_exit_due is '按目标实例扫描到期的未确认回执查询';
comment on index idx_harness_env_operation_exit_receipt_environment is '删除 Environment 时检查操作回执环境的外键引用';
comment on index idx_harness_env_operation_exit_copy_from is '撤权时按复制来源 Environment 查询依赖该环境的远程复制操作';

create table session_blob_ref (
    session_id  bigint          not null check (session_id > 0),
    blob_id     bigint          not null check (blob_id > 0),
    created_at  timestamptz(3)  not null default current_timestamp,
    constraint pk_session_blob_ref primary key (session_id, blob_id),
    constraint fk_session_blob_ref_session foreign key (session_id)
        references harness_session (id) on delete restrict,
    constraint fk_session_blob_ref_blob foreign key (blob_id)
        references storage_blob (id) on delete restrict
);

create index idx_session_blob_ref_blob
    on session_blob_ref (blob_id, session_id);

comment on table session_blob_ref is 'Session 与 storage_blob 的显式引用边：每行恰好对应一次 blob retain，删除时由应用层逐行 release；FK 均为 RESTRICT，深删除必须先删本表';
comment on column session_blob_ref.session_id is '持有该附件的会话 ID';
comment on column session_blob_ref.blob_id is '被引用的正式 Blob ID';
comment on column session_blob_ref.created_at is '建立引用时间';
comment on index idx_session_blob_ref_blob is '按 blob 反向枚举持有它的 Session（深删除与对账）';

create table temp_upload (
    id                   bigint          primary key check (id > 0),
    managed_entry_id     uuid            not null,
    owner_user_id        bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    space_id             bigint          not null check (space_id > 0),
    target_session_id    bigint check (target_session_id > 0),
    target_thread_id     bigint check (target_thread_id > 0),
    creation_key_hash    char(64),
    consumed_session_id  bigint          check (consumed_session_id > 0),
    consumed_thread_id   bigint          check (consumed_thread_id > 0),
    environment_id       bigint          not null references environment (id) on delete restrict check (environment_id > 0),
    cwd                  text            not null check (btrim(cwd) <> ''),
    filename             varchar(512)    not null check (btrim(filename) <> ''),
    declared_media_type  varchar(256)    not null check (btrim(declared_media_type) <> ''),
    size_bytes           bigint          not null check (size_bytes >= 0),
    sha256               char(64)        not null check (sha256 ~ '^[0-9a-f]{64}$'),
    expires_at           timestamptz(3)  not null,
    consumed_at          timestamptz(3),
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    constraint uk_temp_upload_environment_entry unique (environment_id, managed_entry_id),
    constraint fk_temp_upload_target_thread foreign key (target_session_id, target_thread_id)
        references harness_thread (session_id, id) on delete cascade,
    constraint fk_temp_upload_consumed_thread foreign key (consumed_session_id, consumed_thread_id)
        references harness_thread (session_id, id) on delete cascade deferrable initially deferred,
    constraint ck_temp_upload_binding check (
        expires_at > created_at
        and ((target_session_id is not null and target_thread_id is not null and creation_key_hash is null)
            or (target_session_id is null and target_thread_id is null and creation_key_hash is not null))
        and (consumed_at is null) = (consumed_session_id is null)
        and (consumed_at is null) = (consumed_thread_id is null)
        and (creation_key_hash is null or creation_key_hash ~ '^[0-9a-f]{64}$')
        and (consumed_at is null or (consumed_at >= created_at and consumed_at < expires_at
            and (target_session_id is null or (consumed_session_id = target_session_id
                and consumed_thread_id = target_thread_id))))
    )
);

create index idx_temp_upload_expiry on temp_upload (expires_at, id);
create index idx_temp_upload_target_thread on temp_upload (target_session_id, target_thread_id);
create index idx_temp_upload_consumed_thread on temp_upload (consumed_session_id, consumed_thread_id);

comment on table temp_upload is '宿主临时上传回执：原目标与消费后归属分离';
comment on column temp_upload.id is 'Server 分配的上传回执号';
comment on column temp_upload.managed_entry_id is '无外键：宿主卡片内的原始临时文件句柄';
comment on column temp_upload.owner_user_id is '上传者账号 ID';
comment on column temp_upload.space_id is '无外键：空间由应用存储，经空间 SPI 校验';
comment on column temp_upload.target_session_id is '原始目标公开根 Thread 所属 Session ID，与 target_thread_id 成对存在；创建预绑定时为空';
comment on column temp_upload.target_thread_id is '原始目标公开根 Thread ID（应用经 ThreadWorkspaces 核对），目标移除时级联清理回执但不动已归档引用';
comment on column temp_upload.creation_key_hash is '新建或分支创建幂等键与账号及空间绑定的 SHA-256 摘要；既有目标上传时为空';
comment on column temp_upload.consumed_session_id is '消费该回执的 Harness 会话归属 ID，未消费时为空，不反推原始上传目标';
comment on column temp_upload.consumed_thread_id is '接受该回执的实际公开根 Thread ID，用于核对首次归档的冻结目录；未消费时为空';
comment on column temp_upload.environment_id is '宿主文件所在环境 ID';
comment on column temp_upload.cwd is '上传时的工作目录';
comment on column temp_upload.filename is '宿主文件名';
comment on column temp_upload.declared_media_type is '上传方声明的媒体类型，宿主不探测文件格式';
comment on column temp_upload.size_bytes is '宿主已校验的文件字节数';
comment on column temp_upload.sha256 is '宿主已校验的文件 SHA-256 小写十六进制摘要';
comment on column temp_upload.expires_at is '宿主文件过期时间';
comment on column temp_upload.consumed_at is '发送接受时间，未消费时为空';
comment on column temp_upload.created_at is '创建时间';
comment on column temp_upload.updated_at is '最后更新时间';

create table temp_upload_archive (
    session_id      bigint          not null check (session_id > 0),
    temp_upload_id  bigint          not null check (temp_upload_id > 0),
    blob_id         bigint          not null check (blob_id > 0),
    created_at      timestamptz(3)  not null default current_timestamp,
    constraint pk_temp_upload_archive primary key (session_id, temp_upload_id),
    constraint fk_temp_upload_archive_ref foreign key (session_id, blob_id)
        references session_blob_ref (session_id, blob_id) on delete cascade
);

create index idx_temp_upload_archive_ref on temp_upload_archive (session_id, blob_id);

comment on table temp_upload_archive is 'Session 中已保存的 Temp 附件：独立于宿主回执期限，由 Session 的 Blob 引用持有';
comment on column temp_upload_archive.session_id is '所属会话 ID';
comment on column temp_upload_archive.temp_upload_id is '无外键：历史上传标识，存档在回执到期删除后保留';
comment on column temp_upload_archive.blob_id is '归档落盘后的正式 Blob ID';
comment on column temp_upload_archive.created_at is '创建时间';
comment on index idx_temp_upload_archive_ref is '移除 Session Blob 引用时定位随之删除的 Temp 存档';

-- 3. Personal catalog and plugin storage

create table provider (
    id                            bigint          primary key check (id > 0),
    owner_user_id                 bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    name                          varchar(64)     not null,
    name_key                      text            generated always as (lower(btrim(normalize(name, NFKC)))) stored,
    description                   text,
    kind                          varchar(64)     not null,
    base_url                      varchar(512),
    credential                    varchar(512),
    model_call_timeout_millis     bigint,
    model_call_idle_timeout_millis bigint,
    http_retry_status_codes       integer[],
    version                       bigint          not null default 0,
    created_at                    timestamptz(3)  not null default current_timestamp,
    updated_at                    timestamptz(3)  not null default current_timestamp,
    constraint uk_provider_owner_id unique (owner_user_id, id),
    constraint uk_provider_owner_name unique (owner_user_id, name_key),
    constraint ck_provider_timeouts check (
        (model_call_timeout_millis is null or model_call_timeout_millis > 0) and
        (model_call_idle_timeout_millis is null or model_call_idle_timeout_millis > 0)
    ),
    constraint ck_provider_http_retry_status_codes check (
        http_retry_status_codes is null or array_position(http_retry_status_codes, null) is null
    ),
    constraint ck_provider_name check (
        name_key <> '' and
        name !~ '^[[:space:]]'
        and name !~ '[[:space:]]$'
        and char_length(name) > 0
        and position('/' in name) = 0
    ),
    constraint ck_provider_kind check (
        kind in ('openai', 'openai_responses', 'anthropic', 'google')
    ),
    constraint ck_provider_version_nonneg check (version >= 0)
);

comment on table provider is '用户拥有的上游模型服务配置；仍被 Model 引用时不可删除';
comment on column provider.id is '模型提供商唯一标识';
comment on column provider.owner_user_id is '所有者账号 ID';
comment on column provider.name is '展示名称';
comment on column provider.name_key is '同用户内唯一名校验键';
comment on column provider.description is '备注说明';
comment on column provider.kind is '协议类型（openai / openai_responses / anthropic / google）';
comment on column provider.base_url is '自定义接口地址';
comment on column provider.credential is 'API 凭据（数据库字段隔离存储，接口与日志绝不回显明文）';
comment on column provider.model_call_timeout_millis is '模型调用总超时（毫秒）；空表示使用产品默认值';
comment on column provider.model_call_idle_timeout_millis is '模型调用空闲超时（毫秒）；空表示使用产品默认值';
comment on column provider.http_retry_status_codes is 'HTTP 重试状态码白名单；空表示继承系统名单，空数组表示不自动重试任何 HTTP 错误';
comment on column provider.version is '乐观锁版本号（CAS）';
comment on column provider.created_at is '创建时间';
comment on column provider.updated_at is '最近修改时间';

create table model (
    id                 bigint          primary key check (id > 0),
    owner_user_id      bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    name               varchar(128)    not null,
    name_key           text            generated always as (lower(btrim(normalize(name, NFKC)))) stored,
    kind               varchar(16)     not null,
    provider_id        bigint check (provider_id > 0),
    upstream_model_id  varchar(256),
    description        text,
    config             jsonb           not null,
    version            bigint          not null default 0,
    created_at         timestamptz(3)  not null default current_timestamp,
    updated_at         timestamptz(3)  not null default current_timestamp,
    constraint uk_model_owner_id unique (owner_user_id, id),
    constraint uk_model_owner_id_kind unique (owner_user_id, id, kind),
    constraint uk_model_owner_name unique (owner_user_id, name_key),
    constraint ck_model_name check (
        name_key <> '' and
        name !~ '^[[:space:]]'
        and name !~ '[[:space:]]$'
        and char_length(name) > 0
    ),
    constraint ck_model_kind check (kind in ('MODEL', 'GROUP')),
    constraint ck_model_upstream_model_id check (
        upstream_model_id is null or (
            upstream_model_id !~ '^[[:space:]]'
            and upstream_model_id !~ '[[:space:]]$'
            and char_length(upstream_model_id) > 0
        )
    ),
    constraint fk_model_provider foreign key (owner_user_id, provider_id)
        references provider (owner_user_id, id) on delete restrict,
    constraint ck_model_shape check (
        (kind = 'MODEL'
            and provider_id is not null
            and upstream_model_id is not null
            and jsonb_typeof(config) = 'object')
        or (kind = 'GROUP'
            and provider_id is null
            and upstream_model_id is null
            and jsonb_typeof(config) = 'object' and not config ? 'members')
    ),
    constraint ck_model_version_nonneg check (version >= 0)
);

create index idx_model_provider on model (provider_id) where provider_id is not null;

comment on table model is '用户拥有的单模型或模型组配置；仍被 Agent 或模型组引用时不可删除';
comment on column model.id is '模型或模型组唯一标识';
comment on column model.owner_user_id is '所有者账号 ID';
comment on column model.name is '所有者内的逻辑模型名；单 Model 与 Model Group 共用同一名称空间';
comment on column model.name_key is '同用户内唯一名校验键';
comment on column model.kind is 'MODEL 或 GROUP；决定提供商、上游模型标识与配置形状';
comment on column model.provider_id is '单模型绑定的 Provider ID（组必空）';
comment on column model.upstream_model_id is '无外键：上游模型身份不存于 PostgreSQL；MODEL 发往上游 Provider 的真实 wire 模型标识：非空白、无环绕空白、≤256；与逻辑 name 独立且不唯一；GROUP 为 null';
comment on column model.description is '备注说明';
comment on column model.config is '按 kind 存储单模型能力、变体与计价配置或模型组降级与冷却策略；组成员只存于 model_group_member';
comment on column model.version is '乐观锁与模型组版本（CAS）';
comment on column model.created_at is '创建时间';
comment on column model.updated_at is '最近修改时间';

create table model_group_member (
    group_model_id   bigint          not null check (group_model_id > 0),
    position         integer         not null check (position >= 0),
    owner_user_id    bigint          not null check (owner_user_id > 0),
    member_model_id  bigint          not null check (member_model_id > 0),
    variant          varchar(64)     not null check (variant <> '' and variant !~ '^[[:space:]]|[[:space:]]$'),
    group_kind       varchar(16)     generated always as ('GROUP'::varchar(16)) stored,
    member_kind      varchar(16)     generated always as ('MODEL'::varchar(16)) stored,
    created_at       timestamptz(3)  not null default current_timestamp,
    primary key (group_model_id, position),
    unique (group_model_id, member_model_id, variant),
    constraint fk_model_group_member_group foreign key (owner_user_id, group_model_id, group_kind)
        references model (owner_user_id, id, kind) on delete cascade,
    constraint fk_model_group_member_model foreign key (owner_user_id, member_model_id, member_kind)
        references model (owner_user_id, id, kind) on delete restrict
);

create index idx_model_group_member_model on model_group_member (member_model_id);

comment on table model_group_member is '同一所有者下模型组的有序成员及变体；更新时整组替换，删除模型组时级联清除';
comment on column model_group_member.group_model_id is '所属模型组 ID';
comment on column model_group_member.position is '组内有序优先级位置';
comment on column model_group_member.owner_user_id is '冗余所有者 ID（复合外键锁定两端同所有者）';
comment on column model_group_member.member_model_id is '成员单模型 ID';
comment on column model_group_member.variant is '选用的非空规范模型变体名（禁止空串或纯空白）';
comment on column model_group_member.group_kind is '复合外键约束左端必为模型组';
comment on column model_group_member.member_kind is '复合外键约束右端必为单模型';
comment on column model_group_member.created_at is '创建时间';

create table agent (
    id                bigint          primary key check (id > 0),
    owner_user_id     bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    name              varchar(64)     not null,
    name_key          text            generated always as (lower(btrim(normalize(name, NFKC)))) stored,
    description       text,
    driver            varchar(16)     not null,
    environment_id    bigint check (environment_id > 0),
    default_model_id  bigint check (default_model_id > 0),
    system_prompt     text,
    variant           text,
    tools             text[]          not null default '{}',
    use_project_skills boolean        not null default false,
    allow_delegation  boolean        not null default false,
    runtime           text            constraint ck_agent_runtime check (runtime in ('claude', 'codex', 'opencode', 'pi', 'antigravity', 'bottega', 'codebuddy', 'devin', 'dsh', 'factory', 'grok', 'kimi', 'muse', 'qwen', 'qoder')),
    runtime_model     text,
    effort            text,
    native_agent      text,
    launch_args       text[]          not null default '{}',
    deleted_at        timestamptz(3),
    version           bigint          not null default 0,
    created_at        timestamptz(3)  not null default current_timestamp,
    updated_at        timestamptz(3)  not null default current_timestamp,
    constraint uk_agent_owner_id unique (owner_user_id, id),
    constraint fk_agent_default_model foreign key (owner_user_id, default_model_id)
        references model (owner_user_id, id) on delete restrict,
    constraint fk_agent_environment foreign key (owner_user_id, environment_id)
        references environment (owner_user_id, id) on delete restrict,
    constraint ck_agent_environment_shape check (
        (driver = 'builtin' and environment_id is null)
        or (driver = 'local' and environment_id is not null)
    ),
    constraint ck_agent_name check (
        name_key <> '' and
        name !~ '^[[:space:]]'
        and name !~ '[[:space:]]$'
        and char_length(name) > 0
        and position('/' in name) = 0
    ),
    constraint ck_agent_driver_shape check (
        (deleted_at is not null and default_model_id is null)
        or (deleted_at is null and driver = 'builtin' and default_model_id is not null)
        or (deleted_at is null and driver = 'local' and default_model_id is null)
    ),
    constraint ck_agent_config_shape check (
        (driver = 'builtin'
            and runtime is null
            and runtime_model is null
            and effort is null
            and native_agent is null
            and cardinality(launch_args) = 0)
        or (driver = 'local'
            and runtime is not null
            and variant is null
            and system_prompt is null
            and cardinality(tools) = 0)
    ),
    constraint ck_agent_tools_no_null check (array_position(tools, null) is null),
    constraint ck_agent_launch_args_no_null check (array_position(launch_args, null) is null),
    constraint ck_agent_version_nonneg check (version >= 0)
);

create unique index uk_agent_owner_name
    on agent (owner_user_id, environment_id, name_key) nulls not distinct where deleted_at is null;
create index idx_agent_model_reference
    on agent (default_model_id) where default_model_id is not null;

comment on table agent is '用户拥有的 Agent 配置；无历史引用时直接物理删除，存在历史引用时软删除（deleted_at 非空）并释放名称与模型/子代理引用';
comment on column agent.id is 'Agent 唯一标识';
comment on column agent.owner_user_id is '所有者账号 ID';
comment on column agent.name is '展示名称';
comment on column agent.name_key is '同用户同环境内活跃 Agent 唯一校验键';
comment on column agent.description is '简介与适用说明';
comment on column agent.driver is '驱动类型：builtin 或 local';
comment on column agent.environment_id is 'Local 绑定的执行环境；Builtin 为空，环境软删除后保留绑定直至所有者重新绑定';
comment on column agent.default_model_id is 'Builtin 默认模型或模型组 ID（Local 与软删行必空）';
comment on column agent.system_prompt is 'Builtin 系统提示词（Local 必空）';
comment on column agent.variant is 'Builtin 模型变体名（Local 必空）';
comment on column agent.tools is 'Builtin 可选工具名列表（Local 必空，元素不含空值）';
comment on column agent.use_project_skills is '项目技能开关';
comment on column agent.allow_delegation is '是否允许所有者本人跨会话写委派（默认关闭，与内部 subagent 委派许可无关）';
comment on column agent.runtime is 'Local 执行运行时（Builtin 必空，Local 必填）';
comment on column agent.runtime_model is 'Local 模型名（Builtin 必空）';
comment on column agent.effort is 'Local 思考强度（Builtin 必空）';
comment on column agent.native_agent is 'Local 原生代理名（Builtin 必空）';
comment on column agent.launch_args is 'Local 启动参数列表（Builtin 必空，元素不含空值）';
comment on column agent.deleted_at is '软删时间（非空时释放活跃名额）';
comment on column agent.version is '乐观锁版本号（CAS）';
comment on column agent.created_at is '创建时间';
comment on column agent.updated_at is '最近修改时间';

create table agent_subagent (
    authorization_epoch bigint not null default nextval('studio_authorization_epoch'),
    agent_id       bigint          not null check (agent_id > 0),
    subagent_id    bigint          not null check (subagent_id > 0),
    owner_user_id  bigint          not null check (owner_user_id > 0),
    created_at     timestamptz(3)  not null default current_timestamp,
    primary key (agent_id, subagent_id),
    constraint fk_agent_subagent_agent foreign key (owner_user_id, agent_id)
        references agent (owner_user_id, id) on delete cascade,
    constraint fk_agent_subagent_subagent foreign key (owner_user_id, subagent_id)
        references agent (owner_user_id, id) on delete restrict,
    constraint ck_agent_subagent_not_self check (agent_id <> subagent_id)
);

create index idx_agent_subagent_subagent on agent_subagent (subagent_id);

comment on column agent_subagent.authorization_epoch is '本次委派关系建立时的授权序号';
comment on table agent_subagent is '同一所有者的 Agent 委派关系；随父 Agent 配置按差异更新，随父 Agent 删除而清除';
comment on column agent_subagent.agent_id is '父 Agent ID';
comment on column agent_subagent.subagent_id is '被委派子 Agent ID（禁止等于 agent_id）';
comment on column agent_subagent.owner_user_id is '冗余所有者 ID（复合外键锁定两端同所有者）';
comment on column agent_subagent.created_at is '创建时间';

create table skill_repository (
    id             bigint          primary key check (id > 0),
    owner_user_id  bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    repository     text            not null,
    branch         text            not null,
    access_token   varchar(4096),
    commit_id      varchar(64)     not null,
    version        bigint          not null default 0,
    created_at     timestamptz(3)  not null default current_timestamp,
    updated_at     timestamptz(3)  not null default current_timestamp,
    constraint uk_skill_repository_owner_id unique (owner_user_id, id),
    constraint uk_skill_repository_owner_repository unique (owner_user_id, repository),
    constraint ck_skill_repository_repository_nonblank check (btrim(repository) <> ''),
    constraint ck_skill_repository_branch_nonblank check (btrim(branch) <> ''),
    constraint ck_skill_repository_access_token_nonblank check (btrim(access_token) <> ''),
    constraint ck_skill_repository_commit_id check (
        commit_id ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
    ),
    constraint ck_skill_repository_version_nonneg check (version >= 0)
);

comment on table skill_repository is '用户拥有的技能 Git 仓库；全部已选技能来自同一个提交';
comment on column skill_repository.id is '技能仓库唯一标识';
comment on column skill_repository.owner_user_id is '所有者账号 ID';
comment on column skill_repository.repository is '规范化的 HTTPS 仓库地址，创建后不可修改';
comment on column skill_repository.branch is '读取的分支短名';
comment on column skill_repository.access_token is '私有仓库访问令牌（敏感，不回显）；匿名访问时为空';
comment on column skill_repository.commit_id is '无外键：已选技能所在的 Git 提交';
comment on column skill_repository.version is '乐观锁版本号（CAS）';
comment on column skill_repository.created_at is '创建时间';
comment on column skill_repository.updated_at is '最近修改时间';

create table skill (
    id             bigint          primary key check (id > 0),
    owner_user_id  bigint          not null check (owner_user_id > 0),
    repository_id  bigint          not null check (repository_id > 0),
    path           text            not null,
    name           varchar(128)    not null,
    description    text            not null,
    blob_id        bigint          not null check (blob_id > 0),
    created_at     timestamptz(3)  not null default current_timestamp,
    updated_at     timestamptz(3)  not null default current_timestamp,
    constraint uk_skill_owner_id unique (owner_user_id, id),
    constraint uk_skill_repository_path unique (repository_id, path),
    constraint uk_skill_owner_name unique (owner_user_id, name) deferrable initially deferred,
    constraint fk_skill_repository foreign key (owner_user_id, repository_id)
        references skill_repository (owner_user_id, id) on delete restrict,
    constraint fk_skill_blob foreign key (blob_id)
        references storage_blob (id) on delete restrict,
    constraint ck_skill_path_nonblank check (btrim(path) <> ''),
    constraint ck_skill_name_nonblank check (btrim(name) <> '')
);

create index idx_skill_blob on skill (blob_id);

comment on table skill is '用户技能库中的技能，只保留当前内容；每行持有一次技能包 Blob 引用';
comment on column skill.id is '技能唯一标识；仓库更新时同一路径保持不变';
comment on column skill.owner_user_id is '所有者账号 ID（复合外键锁定与仓库同所有者）';
comment on column skill.repository_id is '所属技能仓库 ID';
comment on column skill.path is '仓库内的技能目录；仓库根目录为 .';
comment on column skill.name is '技能名称，同一所有者内唯一且区分大小写';
comment on column skill.description is '技能说明';
comment on column skill.blob_id is '当前技能包 ZIP 的 Blob ID';
comment on column skill.created_at is '创建时间';
comment on column skill.updated_at is '最近内容变更时间';
comment on index uk_skill_owner_name is '事务提交时检查名称唯一，允许一次更新内互换名称';
comment on index idx_skill_blob is '按 Blob 反向查找技能（外键检查）';

create table agent_skill (
    agent_id       bigint          not null check (agent_id > 0),
    skill_id       bigint          not null check (skill_id > 0),
    owner_user_id  bigint          not null check (owner_user_id > 0),
    position       integer         not null,
    created_at     timestamptz(3)  not null default current_timestamp,
    primary key (agent_id, skill_id),
    constraint uk_agent_skill_position unique (agent_id, position),
    constraint fk_agent_skill_agent foreign key (owner_user_id, agent_id)
        references agent (owner_user_id, id) on delete cascade,
    constraint fk_agent_skill_skill foreign key (owner_user_id, skill_id)
        references skill (owner_user_id, id) on delete restrict,
    constraint ck_agent_skill_position_nonneg check (position >= 0)
);

create index idx_agent_skill_skill on agent_skill (skill_id);

comment on table agent_skill is 'Agent 勾选的同一所有者的技能及顺序；随 Agent 删除而清除，删除技能前须先移除引用';
comment on column agent_skill.agent_id is '勾选技能的 Agent ID';
comment on column agent_skill.skill_id is '技能 ID';
comment on column agent_skill.owner_user_id is '冗余所有者 ID（复合外键锁定两端同所有者）';
comment on column agent_skill.position is '排序位置，从小到大；删除技能后允许不连续';
comment on column agent_skill.created_at is '创建时间';
comment on index idx_agent_skill_skill is '按技能反向查找引用它的 Agent';

create table model_group_cooldown (
    group_model_id   bigint          not null check (group_model_id > 0),
    member_model_id  bigint          not null check (member_model_id > 0),
    variant          varchar(64)     not null,
    group_version    bigint          not null,
    cooldown_until   timestamptz(3)  not null,
    created_at       timestamptz(3)  not null default current_timestamp,
    updated_at       timestamptz(3)  not null default current_timestamp,
    constraint pk_model_group_cooldown
        primary key (group_model_id, member_model_id, variant),
    constraint fk_model_group_cooldown_member foreign key (group_model_id, member_model_id, variant)
        references model_group_member (group_model_id, member_model_id, variant) on delete cascade,
    constraint ck_model_group_cooldown_version_nonneg check (group_version >= 0)
);

comment on table model_group_cooldown is 'Model Group 组内成员固定冷却截止时间；PostgreSQL 共享、按组配置版本隔离，到期自然失效';
comment on column model_group_cooldown.group_model_id is '所属模型组 ID';
comment on column model_group_cooldown.member_model_id is '触发冷却的成员单模型 ID';
comment on column model_group_cooldown.variant is '对应变体名';
comment on column model_group_cooldown.group_version is '写入时冻结的组配置版本快照；组配置变更后旧版本冷却不参与选择';
comment on column model_group_cooldown.cooldown_until is '冷却截止时刻';
comment on column model_group_cooldown.created_at is '创建时间';
comment on column model_group_cooldown.updated_at is '最近更新时间';

create table plugin_configuration (
    owner_user_id  bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    plugin_id      varchar(64)     not null,
    config         jsonb           not null,
    version        bigint          not null,
    created_at     timestamptz(3)  not null default current_timestamp,
    updated_at     timestamptz(3)  not null default current_timestamp,
    primary key (owner_user_id, plugin_id),
    constraint ck_plugin_configuration_plugin_id check (
        plugin_id ~ '^[a-z0-9]+([.-][a-z0-9]+)*$'
    ),
    constraint ck_plugin_configuration_version check (version > 0),
    constraint ck_plugin_configuration_config_object check (
        jsonb_typeof(config) = 'object'
    ),
    constraint ck_plugin_configuration_config_budget check (
        octet_length(config::text) <= 65536
    ),
    constraint ck_plugin_configuration_time_order check (updated_at >= created_at)
);

comment on table plugin_configuration is '已安装 Plugin 的当前普通配置：每个所有者的每个 Plugin 一行，秘密不进入本表';
comment on column plugin_configuration.owner_user_id is '配置所属用户 ID';
comment on column plugin_configuration.plugin_id is '无外键：插件安装身份存于 classpath，不存于 PostgreSQL';
comment on column plugin_configuration.config is '按插件 Schema 归一化的普通配置 JSON 对象，文本表示不超过 64 KiB';
comment on column plugin_configuration.version is '乐观锁与配置版本号（CAS）';
comment on column plugin_configuration.created_at is '创建时间';
comment on column plugin_configuration.updated_at is '最近更新时间';

create table plugin_credential (
    owner_user_id        bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    plugin_id            varchar(64)     not null,
    payload              jsonb           not null,
    auth_kind            varchar(16)     not null,
    region               varchar(64),
    expires_at           timestamptz(3),
    next_refresh_at      timestamptz(3),
    status               varchar(32)     not null,
    last_refreshed_at    timestamptz(3),
    last_refresh_error   text,
    refresh_lease_token  uuid,
    refresh_lease_until  timestamptz(3),
    generation           uuid            not null default gen_random_uuid(),
    version              bigint          not null default 0,
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    primary key (owner_user_id, plugin_id),
    constraint ck_plugin_credential_plugin_id check (
        plugin_id ~ '^[a-z0-9]+([.-][a-z0-9]+)*$'
    ),
    constraint ck_plugin_credential_payload_object check (
        jsonb_typeof(payload) = 'object'
    ),
    constraint ck_plugin_credential_payload_budget check (
        octet_length(payload::text) <= 65536
    ),
    constraint ck_plugin_credential_auth_kind check (
        auth_kind in ('STATIC_KEY', 'INTERACTIVE')
    ),
    constraint ck_plugin_credential_auth_shape check (
        (
            auth_kind = 'INTERACTIVE'
            and (region is null or (
                char_length(region) between 1 and 64
                and btrim(region, E' \t\n\r') = region
            ))
            and (next_refresh_at is null or expires_at is not null)
        ) or (
            auth_kind = 'STATIC_KEY'
            and region is null
            and expires_at is null
            and next_refresh_at is null
        )
    ),
    constraint ck_plugin_credential_status check (
        status in ('CONNECTED', 'REFRESH_FAILED', 'REFRESH_UNCERTAIN', 'REAUTH_REQUIRED')
    ),
    constraint ck_plugin_credential_last_refresh_error check (
        last_refresh_error is null or octet_length(last_refresh_error) <= 4096
    ),
    constraint ck_plugin_credential_refresh_lease check (
        (refresh_lease_token is null) = (refresh_lease_until is null)
    ),
    constraint ck_plugin_credential_version check (version >= 0),
    constraint ck_plugin_credential_time_order check (updated_at >= created_at)
);

create index idx_plugin_credential_refresh_due
    on plugin_credential (next_refresh_at) where auth_kind = 'INTERACTIVE';

comment on table plugin_credential is '已认证 Plugin 的凭据：每个所有者的每个 Plugin 至多一行，断连即删除；交互凭据与静态密钥共用本表';
comment on column plugin_credential.owner_user_id is '凭据所属用户 ID';
comment on column plugin_credential.plugin_id is '无外键：插件安装身份存于 classpath，不存于 PostgreSQL';
comment on column plugin_credential.payload is '凭据载荷 JSON 对象；与普通配置隔离存储，接口与日志绝不回显';
comment on column plugin_credential.auth_kind is '凭据认证策略种类：STATIC_KEY 静态密钥不刷新，INTERACTIVE 交互凭据按策略刷新';
comment on column plugin_credential.region is '外部路由区域（如 CN / EN），仅作路由不作凭据种类判定';
comment on column plugin_credential.expires_at is '访问令牌过期时刻（仅 INTERACTIVE）';
comment on column plugin_credential.next_refresh_at is '下一次后台自动续期时刻（仅 INTERACTIVE）';
comment on column plugin_credential.status is '凭据状态：CONNECTED、REFRESH_FAILED、REFRESH_UNCERTAIN 或 REAUTH_REQUIRED';
comment on column plugin_credential.last_refreshed_at is '最近成功刷新时刻';
comment on column plugin_credential.last_refresh_error is '最近一次刷新失败诊断（已脱敏）';
comment on column plugin_credential.refresh_lease_token is '后台刷新租约令牌';
comment on column plugin_credential.refresh_lease_until is '后台刷新租约到期时刻';
comment on column plugin_credential.generation is '凭据代次标识（防旧刷新写回）';
comment on column plugin_credential.version is '凭据乐观锁版本号';
comment on column plugin_credential.created_at is '创建时间';
comment on column plugin_credential.updated_at is '最近更新时间';

create table plugin_auth_attempt (
    owner_user_id   bigint          not null references studio_user (id) on delete restrict check (owner_user_id > 0),
    plugin_id       varchar(64)     not null,
    nonce_hash      char(64)        not null,
    claim_hash      char(64),
    config_version  bigint          not null,
    region          varchar(64),
    state_hash      char(64)        unique,
    verifier        varchar(43),
    outcome         varchar(16),
    expires_at      timestamptz(3)  not null,
    created_at      timestamptz(3)  not null default current_timestamp,
    updated_at      timestamptz(3)  not null default current_timestamp,
    primary key (owner_user_id, plugin_id),
    constraint ck_plugin_auth_attempt_plugin_id check (
        plugin_id ~ '^[a-z0-9]+([.-][a-z0-9]+)*$'
    ),
    constraint ck_plugin_auth_attempt_nonce_hash check (
        nonce_hash ~ '^[0-9a-f]{64}$'
    ),
    constraint ck_plugin_auth_attempt_claim_hash check (
        claim_hash is null or claim_hash ~ '^[0-9a-f]{64}$'
    ),
    constraint ck_plugin_auth_attempt_shape check (
        (state_hash is null or state_hash ~ '^[0-9a-f]{64}$')
        and (verifier is null or verifier ~ '^[A-Za-z0-9_-]{43}$')
        and (verifier is not null) = (state_hash is not null and outcome is null and claim_hash is null)
        and (outcome is null or (outcome in ('SUCCEEDED', 'FAILED', 'UNCERTAIN') and claim_hash is null))
    ),
    constraint ck_plugin_auth_attempt_config_version check (config_version > 0),
    constraint ck_plugin_auth_attempt_region check (char_length(region) between 1 and 64),
    constraint ck_plugin_auth_attempt_expiry_order check (expires_at > created_at),
    constraint ck_plugin_auth_attempt_time_order check (updated_at >= created_at)
);

comment on table plugin_auth_attempt is '交互授权尝试及其有限期回执；每个用户和插件仅保留最近一次尝试';
comment on column plugin_auth_attempt.owner_user_id is '发起授权的用户 ID';
comment on column plugin_auth_attempt.plugin_id is '无外键：插件安装身份存于 classpath，不存于 PostgreSQL';
comment on column plugin_auth_attempt.nonce_hash is '管理面尝试句柄摘要';
comment on column plugin_auth_attempt.claim_hash is '内部一次性认领句柄摘要';
comment on column plugin_auth_attempt.state_hash is 'OAuth state 和预期回调目标的绑定摘要';
comment on column plugin_auth_attempt.verifier is '仅服务端需要的 PKCE verifier，认领时清空';
comment on column plugin_auth_attempt.outcome is '本次尝试的终态，非当前凭据状态';
comment on column plugin_auth_attempt.config_version is '发起授权时的配置版本号';
comment on column plugin_auth_attempt.region is '授权目标区域';
comment on column plugin_auth_attempt.expires_at is '授权尝试过期时刻';
comment on column plugin_auth_attempt.created_at is '发起时间';
comment on column plugin_auth_attempt.updated_at is '最近更新时间';

-- 4. Driver-private storage

create table builtin_model_invocation (
    id                     bigint          primary key check (id > 0),
    thread_id              bigint          not null check (thread_id > 0),
    turn_start_entry_id    bigint          not null check (turn_start_entry_id > 0),
    request_head_entry_id  bigint          not null check (request_head_entry_id > 0),
    request_spec           jsonb           not null check (jsonb_typeof(request_spec) = 'object'),
    status                 varchar(16)     not null,
    attempt                integer         not null check (attempt >= 0),
    stream_checkpoint      jsonb           check (
        stream_checkpoint is null or jsonb_typeof(stream_checkpoint) = 'object'
    ),
    result                 jsonb           check (result is null or jsonb_typeof(result) = 'object'),
    error                  jsonb           check (error is null or jsonb_typeof(error) = 'object'),
    result_entry_id        bigint check (result_entry_id > 0),
    failed_attempts        jsonb           not null check (jsonb_typeof(failed_attempts) = 'array'),
    group_progress         jsonb           check (
        group_progress is null or jsonb_typeof(group_progress) = 'object'
    ),
    requested_at           timestamptz(3),
    created_at             timestamptz(3)  not null default current_timestamp,
    updated_at             timestamptz(3)  not null default current_timestamp,
    constraint fk_builtin_model_invocation_thread foreign key (thread_id)
        references harness_thread (id) on delete restrict,
    constraint fk_builtin_model_invocation_turn_start foreign key (turn_start_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_builtin_model_invocation_request_head foreign key (request_head_entry_id)
        references harness_entry (id) on delete restrict,
    constraint fk_builtin_model_invocation_result foreign key (result_entry_id)
        references harness_entry (id) on delete restrict,
    constraint uk_builtin_model_invocation_turn unique (thread_id, turn_start_entry_id),
    constraint ck_builtin_model_invocation_status check (
        status in (
            'READY',
            'RUNNING',
            'SUCCEEDED',
            'FAILED',
            'CANCELLED',
            'UNKNOWN'
        )
    ),
    constraint ck_builtin_model_invocation_terminal_facts check (
        result is null or error is null
    )
);

create unique index uk_builtin_model_invocation_result
    on builtin_model_invocation (result_entry_id)
    where result_entry_id is not null;
create index idx_builtin_model_invocation_thread_nonterminal
    on builtin_model_invocation (thread_id)
    where status in ('READY', 'RUNNING');
create index idx_builtin_model_invocation_turn_start
    on builtin_model_invocation (turn_start_entry_id);
create index idx_builtin_model_invocation_request_head
    on builtin_model_invocation (request_head_entry_id);

comment on table builtin_model_invocation is 'ModelInvocation：一次 model turn 的 durable 生命周期记录（READY/RUNNING 与四个 terminal）';
comment on column builtin_model_invocation.id is 'ModelInvocation 的全局唯一 ID';
comment on column builtin_model_invocation.thread_id is '所属 Thread';
comment on column builtin_model_invocation.turn_start_entry_id is '本次 turn 的 TURN_START Entry';
comment on column builtin_model_invocation.request_head_entry_id is '创建时的 Thread head（request 头 Entry CAS 快照）';
comment on column builtin_model_invocation.request_spec is '本次模型调用的不可变请求规格（JSON object），按调用时当前 Agent 规划，重试沿用；系统指令由 systemSections 按自然键顺序推导';
comment on column builtin_model_invocation.status is '生命周期状态';
comment on column builtin_model_invocation.attempt is '已持久化 RUNNING 的执行次数（从 0 递增，先于请求发出）';
comment on column builtin_model_invocation.stream_checkpoint is 'RUNNING 流式断点（JSON object，可空）';
comment on column builtin_model_invocation.result is 'terminal 成功结果（ProviderResponse JSON object，usage 仅保留规范化 token 事实，与 error 互斥）';
comment on column builtin_model_invocation.error is 'terminal 失败错误（JSON object，与 result 互斥）';
comment on column builtin_model_invocation.result_entry_id is '结果 Entry（Assistant/AssistantError/AssistantAborted/COMPACTION），全局唯一';
comment on column builtin_model_invocation.failed_attempts is '由 retry policy 驱动的 append-only TRANSIENT 失败 attempt 历史（JSON array）';
comment on column builtin_model_invocation.group_progress is 'Model Group 当前成员游标与该成员普通重试计数（JSON object，仅 memberIndex 与 memberAttempts，单 Model 为 null）';
comment on column builtin_model_invocation.requested_at is '当前已确认 Provider 调用的发起时间；成功历史 metadata 记录实际请求时刻';
comment on column builtin_model_invocation.created_at is '创建时间（毫秒精度）';
comment on column builtin_model_invocation.updated_at is '最后更新时间（毫秒精度）';
comment on index uk_builtin_model_invocation_result is 'resultEntryId 全局唯一（非 null 时）';
comment on index idx_builtin_model_invocation_turn_start is '删除历史 Entry 时检查模型调用所属 TURN_START 的外键引用';
comment on index idx_builtin_model_invocation_request_head is '删除历史 Entry 时检查请求头快照 Entry 的外键引用';

create table local_thread_binding (
    thread_id           bigint          primary key check (thread_id > 0),
    session_id          bigint          not null check (session_id > 0),
    actor_user_id       bigint          not null check (actor_user_id > 0),
    agent_id            bigint          not null check (agent_id > 0),
    environment_id      bigint          not null check (environment_id > 0),
    cwd                 text            not null check (btrim(cwd) <> ''),
    preparation         jsonb           not null check (jsonb_typeof(preparation) = 'object'),
    config_hash         char(64)        not null check (config_hash ~ '^[0-9a-f]{64}$'),
    last_head_entry_id  bigint check (last_head_entry_id > 0),
    native_session_id   text            check (native_session_id is null or btrim(native_session_id) <> ''),
    created_at          timestamptz(3)  not null default current_timestamp,
    updated_at          timestamptz(3)  not null default current_timestamp,
    constraint fk_local_thread_binding_actor foreign key (actor_user_id)
        references studio_user (id) on delete restrict,
    constraint fk_local_thread_binding_agent foreign key (agent_id)
        references agent (id) on delete restrict,
    constraint fk_local_thread_binding_environment foreign key (environment_id)
        references environment (id) on delete restrict,
    constraint fk_local_thread_binding_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete restrict,
    constraint fk_local_thread_binding_head foreign key (session_id, last_head_entry_id)
        references harness_entry (session_id, id) on delete restrict,
    constraint ck_local_thread_binding_session check (
        (last_head_entry_id is null) = (native_session_id is null)
    )
);

comment on table local_thread_binding is 'Thread 的 Local 状态唯一存放处：准入准备结果与最近一次可复用原生会话事实；资产引用不授予权限，历史阻止物理删除';
comment on column local_thread_binding.thread_id is '关联执行线程 ID';
comment on column local_thread_binding.session_id is '所属会话 ID';
comment on column local_thread_binding.actor_user_id is '复用指纹：执行身份账号 ID';
comment on column local_thread_binding.agent_id is '复用指纹：Agent ID';
comment on column local_thread_binding.environment_id is '复用指纹：目标环境 ID';
comment on column local_thread_binding.cwd is '复用指纹：绝对工作目录';
comment on column local_thread_binding.preparation is '准入准备结果：运行时设置（含 Runtime 类型）、版本、能力、平台提示词与技能提示词';
comment on column local_thread_binding.config_hash is '复用指纹：准入准备结果与执行选择的规范摘要';
comment on column local_thread_binding.last_head_entry_id is '上一轮结束时的历史头节点 ID；与 native_session_id 同时为空或同时非空';
comment on column local_thread_binding.native_session_id is '无外键：原生运行时或路由身份不存储于数据库；宿主机原生 CLI 会话 ID（仅作复用指纹，不授权限）；与 last_head_entry_id 同时为空或同时非空';
comment on column local_thread_binding.created_at is '创建时间';
comment on column local_thread_binding.updated_at is '最近更新时间';
create index idx_local_thread_binding_agent on local_thread_binding (agent_id);
create index idx_local_thread_binding_environment on local_thread_binding (environment_id);
create index idx_local_thread_binding_head
    on local_thread_binding (last_head_entry_id)
    where last_head_entry_id is not null;
comment on index idx_local_thread_binding_agent is '删除 Agent 时检查本地线程绑定的外键引用';
comment on index idx_local_thread_binding_environment is '删除 Environment 时检查本地线程绑定的外键引用';
comment on index idx_local_thread_binding_head is '删除历史 Entry 时检查本地线程绑定历史头节点的外键引用';

create table local_execution (
    id                     bigint          primary key check (id > 0),
    session_id             bigint          not null check (session_id > 0),
    thread_id              bigint          not null check (thread_id > 0),
    launch_entry_id        bigint          not null check (launch_entry_id > 0),
    terminal_entry_id      bigint check (terminal_entry_id > 0),
    last_turn_end_entry_id bigint check (last_turn_end_entry_id > 0),
    environment_id         bigint          not null check (environment_id > 0),
    plan                   jsonb           not null check (jsonb_typeof(plan) = 'object'),
    journal                jsonb           not null default '{}'::jsonb check (jsonb_typeof(journal) = 'object'),
    daemon_instance_id     uuid,
    route_generation       uuid,
    native_session_id      text            check (btrim(native_session_id) <> ''),
    stream_epoch           text            check (btrim(stream_epoch) <> ''),
    event_cursor           bigint          check (event_cursor >= 0),
    start_status           varchar(16)     not null default 'READY',
    terminal_status        varchar(16),
    created_at             timestamptz(3)  not null default current_timestamp,
    updated_at             timestamptz(3)  not null default current_timestamp,
    constraint fk_local_execution_environment foreign key (environment_id)
        references environment (id) on delete restrict,
    constraint uk_local_execution_launch unique (thread_id, launch_entry_id),
    constraint fk_local_execution_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete restrict,
    constraint fk_local_execution_launch foreign key (session_id, launch_entry_id)
        references harness_entry (session_id, id) on delete restrict,
    constraint fk_local_execution_terminal foreign key (session_id, terminal_entry_id)
        references harness_entry (session_id, id) on delete restrict,
    constraint fk_local_execution_last_turn_end foreign key (session_id, last_turn_end_entry_id)
        references harness_entry (session_id, id) on delete restrict,
    constraint ck_local_execution_route check (
        (start_status = 'READY' and daemon_instance_id is null and route_generation is null)
        or (start_status in ('STARTING', 'ACCEPTED') and daemon_instance_id is not null and route_generation is not null)
    ),
    constraint ck_local_execution_cursor check ((stream_epoch is null) = (event_cursor is null)),
    constraint ck_local_execution_terminal check (
        (terminal_status is null and terminal_entry_id is null)
        or (terminal_status is not null and terminal_status in ('SUCCEEDED', 'FAILED', 'CANCELLED')
            and terminal_entry_id is not null and terminal_entry_id <> launch_entry_id)
    )
);

create index idx_local_execution_thread_open
    on local_execution (thread_id) where terminal_status is null;
create index idx_local_execution_environment
    on local_execution (environment_id);
create index idx_local_execution_launch_entry
    on local_execution (launch_entry_id);
create index idx_local_execution_terminal_entry
    on local_execution (terminal_entry_id)
    where terminal_entry_id is not null;
create index idx_local_execution_last_turn_end_entry
    on local_execution (last_turn_end_entry_id)
    where last_turn_end_entry_id is not null;

comment on table local_execution is '原生执行 ID 对应 durable_work(LOCAL_EXECUTION, id)；一个原生进程可经历多轮；开始准入、消费游标与逻辑终态分别持久化，实际退出另记账';
comment on column local_execution.id is 'Local 原生执行（原生进程运行）唯一标识与 runId，不是逻辑 TurnIdentity.controlId';
comment on column local_execution.session_id is '所属会话 ID';
comment on column local_execution.thread_id is '所属线程 ID';
comment on column local_execution.launch_entry_id is '启动原生执行时的起点 Entry ID：普通输入为 NATIVE_LAUNCH，手动原生压缩为 COMPACTION_START';
comment on column local_execution.terminal_entry_id is '执行结算落盘的最终事实 Entry ID：TURN_END，手动原生压缩为 COMPACTION_END，未进入模型回合时为 NATIVE_TERMINAL';
comment on column local_execution.last_turn_end_entry_id is '最近一个闭合边界的 Entry ID：TURN_END，手动原生压缩为 COMPACTION_END';
comment on column local_execution.environment_id is '目标环境 ID';
comment on column local_execution.plan is '不可变启动计划快照；接受时由 Server 按文本量预估，协议计划序列化后 256 KiB 上限由 Daemon 校验';
comment on column local_execution.journal is '可变执行日志：嵌套步骤检查点 checkpoint、交互记录与回执';
comment on column local_execution.daemon_instance_id is '无外键：原生运行时或路由身份不存储于数据库；冻结的 Daemon 实例 ID';
comment on column local_execution.route_generation is '无外键：原生运行时或路由身份不存储于数据库；冻结的路由代次 ID';
comment on column local_execution.native_session_id is '无外键：原生运行时或路由身份不存储于数据库；宿主机返回的原生会话 ID，检查点不重复保存';
comment on column local_execution.stream_epoch is '已提交事件流代次';
comment on column local_execution.event_cursor is '已持久化并 ACK 的最新事件游标';
comment on column local_execution.start_status is '启动对账状态：READY → STARTING → ACCEPTED（终态由 terminal_status 记录）';
comment on column local_execution.terminal_status is '原生执行终态结论';
comment on column local_execution.created_at is '创建时间';
comment on column local_execution.updated_at is '最近更新时间';
comment on index idx_local_execution_thread_open is '按线程检索 terminal_status 为空的 Local 原生执行';
comment on index idx_local_execution_environment is '删除 Environment 时检查 Local 原生执行的外键引用';
comment on index idx_local_execution_launch_entry is '删除历史 Entry 时检查 Local 启动位置的外键引用';
comment on index idx_local_execution_terminal_entry is '删除历史 Entry 时检查 Local 最终事实位置的外键引用';
comment on index idx_local_execution_last_turn_end_entry is '删除历史 Entry 时检查 Local 最近闭合位置的外键引用';

create table local_subagent (
    run_id        bigint          not null check (run_id > 0),
    subagent_id   varchar(256)    not null check (btrim(subagent_id) <> ''),
    session_id    bigint          not null check (session_id > 0),
    thread_id     bigint          not null check (thread_id > 0),
    parent_id     varchar(256),
    tool_call_id  varchar(256),
    title         varchar(200),
    status        varchar(16)     not null,
    incomplete    boolean         not null default false,
    ended_at      timestamptz(3),
    created_at    timestamptz(3)  not null default current_timestamp,
    updated_at    timestamptz(3)  not null default current_timestamp,
    constraint pk_local_subagent primary key (run_id, subagent_id),
    constraint fk_local_subagent_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete restrict,
    constraint ck_local_subagent_status
        check (status in ('RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'UNKNOWN')),
    constraint ck_local_subagent_ended check ((status = 'RUNNING') = (ended_at is null))
);
create index idx_local_subagent_thread on local_subagent (session_id, thread_id);

comment on table local_subagent is '原生子 Agent 的执行过程，仅供查看：不是 Thread，不参与调度、模型上下文与历史交接；原生执行记录清理后仍随会话保留';
comment on column local_subagent.run_id is '无外键：所属 Local 原生执行 ID，执行记录确认退出后会删除';
comment on column local_subagent.subagent_id is '无外键：原生运行时或路由身份不存储于数据库；同一次执行内唯一的原生子 Agent 标识';
comment on column local_subagent.session_id is '所属会话 ID';
comment on column local_subagent.thread_id is '启动它的线程 ID';
comment on column local_subagent.parent_id is '无外键：上级子 Agent 标识；由主 Agent 启动时为空，上级没有可展示内容时可能没有对应行';
comment on column local_subagent.tool_call_id is '无外键：启动它的原生工具调用 ID；运行时未提供时为空';
comment on column local_subagent.title is '任务标题';
comment on column local_subagent.status is '原生报告的状态；执行结束时仍未报告结束的记为 UNKNOWN';
comment on column local_subagent.incomplete is '是否有内容因大小限制或积压而未保存';
comment on column local_subagent.ended_at is '收到结束状态的时间';
comment on column local_subagent.created_at is '首次收到内容的时间';
comment on column local_subagent.updated_at is '最近更新时间';
comment on index idx_local_subagent_thread is '按会话列出子 Agent，并在删除 Thread 时检查外键引用';

create table local_subagent_item (
    run_id       bigint          not null check (run_id > 0),
    subagent_id  varchar(256)    not null,
    item_index   integer         not null check (item_index >= 0),
    revision     bigint          not null check (revision > 0),
    kind         varchar(16)     not null check (kind in ('TEXT', 'THINKING', 'TOOL')),
    content      jsonb           not null check (jsonb_typeof(content) = 'object'),
    created_at   timestamptz(3)  not null default current_timestamp,
    updated_at   timestamptz(3)  not null default current_timestamp,
    constraint pk_local_subagent_item primary key (run_id, subagent_id, item_index),
    constraint fk_local_subagent_item_subagent foreign key (run_id, subagent_id)
        references local_subagent (run_id, subagent_id) on delete restrict
);

comment on table local_subagent_item is '原生子 Agent 按出现顺序排列的文字、思考与工具调用';
comment on column local_subagent_item.run_id is '所属 Local 原生执行 ID';
comment on column local_subagent_item.subagent_id is '所属子 Agent 标识';
comment on column local_subagent_item.item_index is '出现顺序；工具状态变化时更新同一行';
comment on column local_subagent_item.revision is '最近写入该行的事件游标，用于增量读取';
comment on column local_subagent_item.kind is '内容类型：文字、思考、工具';
comment on column local_subagent_item.content is '文字与思考为 text；工具为调用参数、结果与截断信息';
comment on column local_subagent_item.created_at is '首次保存的时间';
comment on column local_subagent_item.updated_at is '最近更新时间';

-- 5. Product tables: ChatSpace

create table chat_space (
    id                   bigint          not null check (id > 0),
    title                varchar(256)    not null,
    default_for_user_id  bigint check (default_for_user_id > 0),
    archived_at          timestamptz(3),
    unarchived_at        timestamptz(3),
    version              bigint          not null default 0,
    created_at           timestamptz(3)  not null default current_timestamp,
    updated_at           timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space primary key (id),
    constraint uk_chat_space_default_user unique (default_for_user_id),
    constraint fk_chat_space_default_user foreign key (default_for_user_id)
        references studio_user (id) on delete restrict,
    constraint ck_chat_space_title check (btrim(title) <> ''),
    constraint ck_chat_space_version check (version >= 0),
    constraint ck_chat_space_default_active check (default_for_user_id is null or archived_at is null)
);

comment on table chat_space is 'ChatSpace 边界；归档不移除目录、资源或执行历史，默认空间不能归档';
comment on column chat_space.id is 'ChatSpace ID，也是空间树的标识';
comment on column chat_space.title is '空间名称';
comment on column chat_space.default_for_user_id is '该用户唯一的默认空间；默认空间不可归档';
comment on column chat_space.archived_at is '归档时间；为空表示活跃';
comment on column chat_space.unarchived_at is '最近一次取消归档时间；从未取消归档时为空';
comment on column chat_space.version is '空间配置版本，不因目录结构变化递增';
comment on column chat_space.created_at is '创建时间';
comment on column chat_space.updated_at is '更新时间';

create table chat_space_member (
    authorization_epoch bigint not null default nextval('studio_authorization_epoch'),
    space_id    bigint          not null check (space_id > 0),
    user_id     bigint          not null check (user_id > 0),
    role        varchar(16)     not null,
    created_at  timestamptz(3)  not null default current_timestamp,
    updated_at  timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_member primary key (space_id, user_id),
    constraint fk_chat_space_member_space foreign key (space_id)
        references chat_space (id) on delete restrict,
    constraint fk_chat_space_member_user foreign key (user_id)
        references studio_user (id) on delete restrict,
    constraint ck_chat_space_member_role check (role in ('OWNER', 'MEMBER'))
);

create index idx_chat_space_member_user on chat_space_member (user_id, space_id);

comment on column chat_space_member.authorization_epoch is '本次加入时的授权序号，角色更新不改变序号';
comment on table chat_space_member is 'ChatSpace 中的用户成员及角色；移除成员时级联清除该成员在空间中的分享关系';
comment on column chat_space_member.space_id is '所属空间 ID';
comment on column chat_space_member.user_id is '成员账号 ID';
comment on column chat_space_member.role is '空间角色：`OWNER` 或 `MEMBER`';
comment on column chat_space_member.created_at is '创建时间';
comment on column chat_space_member.updated_at is '更新时间';

create table chat_space_environment (
    authorization_epoch bigint not null default nextval('studio_authorization_epoch'),
    space_id           bigint          not null check (space_id > 0),
    environment_id     bigint          not null check (environment_id > 0),
    shared_by_user_id  bigint          not null check (shared_by_user_id > 0),
    created_at         timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_environment primary key (space_id, environment_id),
    constraint fk_chat_space_environment_member foreign key (space_id, shared_by_user_id)
        references chat_space_member (space_id, user_id) on delete cascade,
    constraint fk_chat_space_environment_owner_asset foreign key (shared_by_user_id, environment_id)
        references environment (owner_user_id, id) on delete cascade
);

create index idx_chat_space_environment_asset
    on chat_space_environment (environment_id, space_id);
create index idx_chat_space_environment_sharer on chat_space_environment (space_id, shared_by_user_id);

comment on column chat_space_environment.authorization_epoch is '本次环境共享建立时的授权序号';
comment on table chat_space_environment is '空间成员向 ChatSpace 分享自有 Environment 的关系；取消分享、移除成员或资产归档及删除时清除';
comment on column chat_space_environment.space_id is '共享目标空间 ID';
comment on column chat_space_environment.environment_id is '被共享的 Environment ID';
comment on column chat_space_environment.shared_by_user_id is '分享人账号 ID（复合外键同时校验成员身份与环境所有权）';
comment on column chat_space_environment.created_at is '创建时间';

create table chat_space_agent (
    authorization_epoch bigint not null default nextval('studio_authorization_epoch'),
    space_id           bigint          not null check (space_id > 0),
    agent_id           bigint          not null check (agent_id > 0),
    shared_by_user_id  bigint          not null check (shared_by_user_id > 0),
    created_at         timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_agent primary key (space_id, agent_id),
    constraint fk_chat_space_agent_member foreign key (space_id, shared_by_user_id)
        references chat_space_member (space_id, user_id) on delete cascade,
    constraint fk_chat_space_agent_owner_asset foreign key (shared_by_user_id, agent_id)
        references agent (owner_user_id, id) on delete cascade
);

create index idx_chat_space_agent_asset on chat_space_agent (agent_id, space_id);
create index idx_chat_space_agent_sharer on chat_space_agent (space_id, shared_by_user_id);

comment on column chat_space_agent.authorization_epoch is '本次 Agent 共享建立时的授权序号';
comment on table chat_space_agent is '空间成员向 ChatSpace 分享自有 Agent 的关系；取消分享、移除成员或资产归档及删除时清除';
comment on column chat_space_agent.space_id is '共享目标空间 ID';
comment on column chat_space_agent.agent_id is '被共享的 Agent ID';
comment on column chat_space_agent.shared_by_user_id is '分享人账号 ID（复合外键同时校验成员身份与 Agent 所有权）';
comment on column chat_space_agent.created_at is '创建时间';

-- 公开根执行控制之间的显式委派关联：只记录控制标识与目标命令坐标，不新增 Run/Task 生命周期实体。
create table chat_space_delegation (
    source_control_id  bigint          not null check (source_control_id > 0),
    command_key        uuid            not null,
    request_hash       char(64)        not null,
    source_thread_id   bigint check (source_thread_id > 0),
    actor_user_id      bigint          not null check (actor_user_id > 0),
    space_id           bigint          not null check (space_id > 0),
    target_thread_id   bigint          not null check (target_thread_id > 0),
    target_sequence    bigint          not null check (target_sequence > 0),
    target_control_id  bigint          not null check (target_control_id > 0),
    starts_control     boolean         not null,
    created_at         timestamptz(3)  not null default current_timestamp,
    primary key (source_control_id, command_key),
    constraint uk_chat_space_delegation_target_command unique (target_thread_id, target_sequence),
    constraint ck_chat_space_delegation_request_hash check (request_hash ~ '^[0-9a-f]{64}$'),
    constraint fk_chat_space_delegation_source_thread foreign key (source_thread_id)
        references harness_thread (id) on delete set null,
    constraint fk_chat_space_delegation_actor foreign key (actor_user_id)
        references studio_user (id) on delete cascade,
    constraint fk_chat_space_delegation_space foreign key (space_id)
        references chat_space (id) on delete cascade,
    constraint fk_chat_space_delegation_target_command foreign key (target_thread_id, target_sequence)
        references harness_thread_command (thread_id, sequence) on delete cascade,
    constraint fk_chat_space_delegation_target_control foreign key (target_control_id)
        references harness_control_authorization (control_id) on delete cascade
);

create index idx_chat_space_delegation_target_control on chat_space_delegation (target_control_id);
create index idx_chat_space_delegation_source_thread on chat_space_delegation (source_thread_id);
create index idx_chat_space_delegation_space on chat_space_delegation (space_id);

comment on table chat_space_delegation is '同空间公开根执行控制之间的显式委派控制关联（按来源控制标识关联目标命令与目标控制标识）';
comment on column chat_space_delegation.source_control_id is '无外键：来源控制删除后仍须保留委派记录，防止目标继续派发';
comment on column chat_space_delegation.command_key is '委派指令幂等键（--key），在同一来源控制内唯一';
comment on column chat_space_delegation.request_hash is '委派请求参数哈希；精确重放要求与首次请求完全一致';
comment on column chat_space_delegation.source_thread_id is '来源公开根 Thread ID；来源深删时置空并保留委派链记录，避免仍在运行的目标控制绕过递归限制';
comment on column chat_space_delegation.actor_user_id is '发起委派并获授权的账号 ID';
comment on column chat_space_delegation.space_id is '委派约束空间 ID（来源与目标必须同属该空间）';
comment on column chat_space_delegation.target_thread_id is '目标公开根 Thread ID';
comment on column chat_space_delegation.target_sequence is '已派发目标命令序号；与目标 Thread 共同唯一归属一条委派记录';
comment on column chat_space_delegation.target_control_id is '目标命令所属控制标识';
comment on column chat_space_delegation.starts_control is '本次指令是否新建目标执行控制；仅新建控制的派发授权停止该控制，append 不授权';
comment on column chat_space_delegation.created_at is '创建时间';

create table chat_space_group (
    id               bigint          not null check (id > 0),
    space_id         bigint          not null check (space_id > 0),
    parent_group_id  bigint check (parent_group_id > 0),
    kind             varchar(16)     not null default 'NORMAL',
    name             varchar(256)    not null,
    name_key         text            generated always as (lower(btrim(normalize(name, NFKC)))) stored,
    position         integer,
    created_at       timestamptz(3)  not null default current_timestamp,
    updated_at       timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_group primary key (id),
    constraint uk_chat_space_group_space_id unique (space_id, id),
    constraint fk_chat_space_group_space foreign key (space_id)
        references chat_space (id) on delete restrict,
    constraint fk_chat_space_group_parent foreign key (space_id, parent_group_id)
        references chat_space_group (space_id, id) on delete restrict,
    constraint uk_chat_space_group_name unique nulls not distinct
        (space_id, parent_group_id, kind, name_key),
    constraint uk_chat_space_group_position unique nulls not distinct
        (space_id, parent_group_id, kind, position) deferrable initially deferred,
    constraint ck_chat_space_group_parent check (parent_group_id is distinct from id),
    constraint ck_chat_space_group_name check (btrim(name) <> '' and name_key <> ''),
    constraint ck_chat_space_group_kind check (
        (kind = 'NORMAL' and parent_group_id is not null and position is not null and position >= 0) or
        (kind in ('ROOT', 'TRASH') and parent_group_id is null and position is null)
    )
);

comment on table chat_space_group is '空间目录分组；跨空间父关系由复合外键禁止，跨父级移动持 ROOT 锁校验无环';
comment on column chat_space_group.id is '分组 ID';
comment on column chat_space_group.space_id is '所属 ChatSpace';
comment on column chat_space_group.parent_group_id is '同一空间的父分组；仅 ROOT 和 TRASH 无父级';
comment on column chat_space_group.kind is 'ROOT 普通目录根；TRASH 垃圾箱；NORMAL 普通分组';
comment on column chat_space_group.name is '分组名称';
comment on column chat_space_group.name_key is '同级名称键：lower(btrim(normalize(name, NFKC)))';
comment on column chat_space_group.position is '同级分组中从零开始的顺序';
comment on column chat_space_group.created_at is '创建时间';
comment on column chat_space_group.updated_at is '更新时间';

create table chat_space_creation (
    space_id              bigint          not null check (space_id > 0),
    actor_user_id         bigint          not null check (actor_user_id > 0),
    kind                  varchar(16)     not null,
    scope_id              bigint          not null check (scope_id > 0),
    request_key            uuid            not null,
    request_hash           char(64)        not null check (request_hash ~ '^[0-9a-f]{64}$'),
    session_id             bigint          not null check (session_id > 0),
    thread_id              bigint          not null check (thread_id > 0),
    owner_token            uuid,
    lease_until            timestamptz(3),
    checkout_environment_id bigint        check (checkout_environment_id > 0),
    checkout_daemon_instance_id uuid,
    checkout_source_head   bigint          check (checkout_source_head > 0),
    checkout_from_commit   varchar(64)     check (checkout_from_commit ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    checkout_current_files boolean,
    state                  varchar(16)     not null,
    created_at             timestamptz(3)  not null default current_timestamp,
    updated_at             timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_creation primary key (space_id, actor_user_id, kind, scope_id, request_key),
    constraint uk_chat_space_creation_thread unique (thread_id),
    constraint ck_chat_space_creation_kind check (kind in ('SESSION', 'FORK', 'BRANCH', 'SCHEDULE')),
    constraint ck_chat_space_creation_scope check (kind not in ('SESSION', 'FORK') or scope_id = space_id),
    constraint ck_chat_space_creation_state check (state in ('PREPARING', 'ACCEPTED', 'ABORTED', 'DELETED')),
    constraint ck_chat_space_creation_lease check (
        (state = 'PREPARING' and owner_token is not null and lease_until is not null) or
        (state <> 'PREPARING' and owner_token is null and lease_until is null)
    ),
    constraint ck_chat_space_creation_checkout check (
        (checkout_environment_id is null and checkout_daemon_instance_id is null and
         checkout_source_head is null and checkout_from_commit is null and checkout_current_files is null) or
        (state = 'PREPARING' and checkout_environment_id is not null and
         checkout_daemon_instance_id is not null and checkout_current_files is not null and
         (kind <> 'SESSION' or checkout_source_head is null and checkout_from_commit is null) and
         (kind not in ('FORK', 'BRANCH') or checkout_source_head is not null) and
         (not checkout_current_files or checkout_source_head is not null and checkout_from_commit is not null))
    ),
    constraint fk_chat_space_creation_actor foreign key (actor_user_id) references studio_user (id) on delete restrict,
    constraint fk_chat_space_creation_space foreign key (space_id) references chat_space (id) on delete restrict
);
create index idx_chat_space_creation_preparing_lease on chat_space_creation (lease_until) where state = 'PREPARING';
create index idx_chat_space_creation_session on chat_space_creation (session_id) where state = 'ACCEPTED';
comment on table chat_space_creation is '跨事务创建预约与结果墓碑；保留首次目标，重放不重新准备宿主';
comment on column chat_space_creation.space_id is '目标空间';
comment on column chat_space_creation.actor_user_id is '创建请求账号';
comment on column chat_space_creation.kind is '会话、Fork、分支或排期';
comment on column chat_space_creation.scope_id is '无外键：按创建种类指向目标空间、来源 Thread 或排期，来源删除后仍保留请求作用域';
comment on column chat_space_creation.request_key is '作用域内请求键';
comment on column chat_space_creation.request_hash is '规范请求 SHA-256 摘要';
comment on column chat_space_creation.session_id is '无外键：接纳前预留或复用的 Session ID，永久删除后保留墓碑';
comment on column chat_space_creation.thread_id is '无外键：接纳前首次预留的目标 Thread ID，永久删除后保留墓碑';
comment on column chat_space_creation.owner_token is '准备持有者的随机票据';
comment on column chat_space_creation.lease_until is '准备租期上界；过期不能自动重做';
comment on column chat_space_creation.checkout_environment_id is '无外键：准备时托管目标环境，环境撤除后仍保留未知证据';
comment on column chat_space_creation.checkout_daemon_instance_id is '无外键：准备时受信 Daemon 代次，只用于同代核实，不绑定连接行生命周期';
comment on column chat_space_creation.checkout_source_head is '准备时来源头；无外键：保留历史证据，不绑定来源条目生命周期';
comment on column chat_space_creation.checkout_from_commit is '发出托管 checkout 时选定的提交；非从版本分叉时为空';
comment on column chat_space_creation.checkout_current_files is '是否按当前文件快照准备，接纳时仍需复核来源空闲';
comment on column chat_space_creation.state is '准备中、已接纳、已终止、已永久删除';
comment on column chat_space_creation.created_at is '预约时间';
comment on column chat_space_creation.updated_at is '状态更新时间';

create table chat_space_session (
    session_id            bigint          not null check (session_id > 0),
    space_id              bigint          not null check (space_id > 0),
    group_id              bigint          not null check (group_id > 0),
    position              integer         not null,
    environment_id        bigint          not null check (environment_id > 0),
    cwd                   text,
    workspace_mode        varchar(16)     not null,
    created_by_user_id    bigint          not null check (created_by_user_id > 0),
    created_at            timestamptz(3)  not null default current_timestamp,
    updated_at            timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_session primary key (session_id),
    constraint uk_chat_space_session_space unique (space_id, session_id),
    constraint uk_chat_space_session_mode unique (session_id, workspace_mode),
    constraint fk_chat_space_session_space foreign key (space_id)
        references chat_space (id) on delete restrict,
    constraint fk_chat_space_session_group foreign key (space_id, group_id)
        references chat_space_group (space_id, id) on delete restrict,
    constraint fk_chat_space_session_session foreign key (session_id)
        references harness_session (id) on delete restrict,
    constraint fk_chat_space_session_environment foreign key (environment_id)
        references environment (id) on delete restrict,
    constraint fk_chat_space_session_creator foreign key (created_by_user_id)
        references studio_user (id) on delete restrict,
    constraint uk_chat_space_session_position unique nulls not distinct
        (space_id, group_id, position) deferrable initially deferred,
    constraint ck_chat_space_session_cwd check (
        (workspace_mode = 'MANAGED' and cwd is null) or
        (workspace_mode = 'EXISTING' and cwd is not null and btrim(cwd) <> '')
    ),
    constraint ck_chat_space_session_workspace_mode check (workspace_mode in ('MANAGED', 'EXISTING')),
    constraint ck_chat_space_session_position check (position >= 0)
);

create index idx_chat_space_session_environment
    on chat_space_session (environment_id, session_id);

comment on table chat_space_session is 'Session 在空间中的唯一放置；标题保留在 Session';
comment on column chat_space_session.session_id is '所属 Session ID';
comment on column chat_space_session.space_id is '所属 ChatSpace';
comment on column chat_space_session.group_id is '同一空间内的实际分组，根级指向 ROOT';
comment on column chat_space_session.position is '分组内 Session 序列中从零开始的顺序';
comment on column chat_space_session.environment_id is 'Session 创建时绑定的环境；删除被引用的环境受限';
comment on column chat_space_session.cwd is 'EXISTING 绑定的共享工作目录；MANAGED 恒为 NULL，实际目录按公开 Thread 记录';
comment on column chat_space_session.workspace_mode is '目录模式：MANAGED 托管分支目录，EXISTING 共享已有目录';
comment on column chat_space_session.created_by_user_id is '创建该放置的账号';
comment on column chat_space_session.created_at is '创建时间';
comment on column chat_space_session.updated_at is '更新时间';

create table chat_space_trash_confirmation (
    space_id             bigint    not null check (space_id > 0),
    session_id           bigint    not null check (session_id > 0),
    actor_id             bigint    not null check (actor_id > 0),
    token                uuid      not null,
    scope_hash           char(64)  not null,
    placed_session_ids   bigint[]         not null check (cardinality(placed_session_ids) > 0 and 0 < all(placed_session_ids) and array_position(placed_session_ids, null) is null),
    created_at           timestamptz(3)   not null default current_timestamp,
    updated_at           timestamptz(3)   not null default current_timestamp,
    constraint pk_chat_space_trash_confirmation primary key (space_id, actor_id, session_id),
    constraint fk_chat_space_trash_confirmation_placement foreign key (space_id, session_id)
        references chat_space_session (space_id, session_id) on delete cascade,
    constraint fk_chat_space_trash_confirmation_member foreign key (space_id, actor_id)
        references chat_space_member (space_id, user_id) on delete cascade
);

comment on table chat_space_trash_confirmation is 'Owner 对当前垃圾箱会话删除范围的待提交确认';
comment on column chat_space_trash_confirmation.space_id is '所属 ChatSpace';
comment on column chat_space_trash_confirmation.session_id is '待删除的主会话';
comment on column chat_space_trash_confirmation.actor_id is '请求确认的空间 Owner';
comment on column chat_space_trash_confirmation.token is '本次确认的随机令牌';
comment on column chat_space_trash_confirmation.scope_hash is '待删除会话和执行分支的范围摘要';
comment on column chat_space_trash_confirmation.placed_session_ids is '删除范围内独立放置的会话 ID，用于恢复时撤销确认';
comment on column chat_space_trash_confirmation.created_at is '创建时间';
comment on column chat_space_trash_confirmation.updated_at is '更新时间';

create table chat_space_rebuild_confirmation (
    space_id    bigint not null check (space_id > 0),
    actor_id    bigint not null check (actor_id > 0),
    session_id  bigint not null check (session_id > 0),
    thread_id   bigint not null check (thread_id > 0),
    token       uuid not null unique,
    scope_hash  varchar(64) not null check (scope_hash ~ '^[0-9a-f]{64}$'),
    expires_at  timestamptz not null,
    created_at  timestamptz(3) not null default current_timestamp,
    updated_at  timestamptz(3) not null default current_timestamp,
    constraint pk_chat_space_rebuild_confirmation primary key (space_id, actor_id, session_id),
    constraint fk_chat_space_rebuild_confirmation_member foreign key (space_id, actor_id)
        references chat_space_member (space_id, user_id) on delete cascade,
    constraint fk_chat_space_rebuild_confirmation_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete cascade
);

create index idx_chat_space_rebuild_confirmation_thread on chat_space_rebuild_confirmation (session_id, thread_id);

comment on table chat_space_rebuild_confirmation is 'Owner 对托管会话工作区重建的单次确认，每个会话仅保留该操作者最近一次预览';
comment on column chat_space_rebuild_confirmation.space_id is '所属空间';
comment on column chat_space_rebuild_confirmation.actor_id is '发起重建预览的 Owner';
comment on column chat_space_rebuild_confirmation.session_id is '受重建影响的会话';
comment on column chat_space_rebuild_confirmation.thread_id is '发起重建的目标分支';
comment on column chat_space_rebuild_confirmation.token is '随机单次确认令牌';
comment on column chat_space_rebuild_confirmation.scope_hash is '宿主、工作区状态与公开分支范围摘要';
comment on column chat_space_rebuild_confirmation.expires_at is '数据库时钟计算的确认截止时间';
comment on column chat_space_rebuild_confirmation.created_at is '创建时间';
comment on column chat_space_rebuild_confirmation.updated_at is '最近一次预览更新时间';

create table chat_space_thread_workspace (
    session_id            bigint          not null check (session_id > 0),
    thread_id             bigint          not null check (thread_id > 0),
    cwd                   text            not null,
    initial_commit        text            not null,
    created_at            timestamptz(3)  not null default current_timestamp,
    workspace_mode        varchar(16)     generated always as ('MANAGED'::varchar(16)) stored,
    constraint pk_chat_space_thread_workspace primary key (thread_id),
    constraint fk_chat_space_thread_workspace_session foreign key (session_id, workspace_mode)
        references chat_space_session (session_id, workspace_mode) on delete cascade,
    -- 同 Session 复合引用并随 Harness Thread 深删清理
    constraint fk_chat_space_thread_workspace_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete cascade,
    constraint ck_chat_space_thread_workspace_cwd check (btrim(cwd) <> ''),
    constraint ck_chat_space_thread_workspace_commit check (
        initial_commit ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
    )
);

create index idx_chat_space_thread_workspace_session
    on chat_space_thread_workspace (session_id, thread_id);

comment on table chat_space_thread_workspace is 'MANAGED Session 各公开根 Thread 的实际托管工作目录与初始文件版本';
comment on column chat_space_thread_workspace.session_id is '所属 Session ID；与 Thread 复合外键强制同 Session';
comment on column chat_space_thread_workspace.thread_id is '公开根 Thread ID；每个 Thread 一棵托管工作树';
comment on column chat_space_thread_workspace.cwd is 'Daemon 返回并冻结的实际绝对工作目录';
comment on column chat_space_thread_workspace.initial_commit is '该公开 Thread 工作树准备完成时的初始 Git 提交 ID';
comment on column chat_space_thread_workspace.created_at is '创建时间';
comment on column chat_space_thread_workspace.workspace_mode is '固定为 MANAGED，复合外键只允许引用托管会话';

create table chat_space_schedule_creation (
    schedule_id     bigint          not null check (schedule_id > 0),
    actor_user_id   bigint          not null check (actor_user_id > 0),
    space_id        bigint          not null check (space_id > 0),
    request_key     uuid            not null,
    request_hash    char(64)        not null,
    deleted_at      timestamptz(3),
    created_at      timestamptz(3)  not null default current_timestamp,
    updated_at      timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_schedule_creation primary key (schedule_id),
    constraint uk_chat_space_schedule_creation_request unique (actor_user_id, space_id, request_key),
    constraint fk_chat_space_schedule_creation_actor foreign key (actor_user_id)
        references studio_user (id) on delete restrict,
    constraint fk_chat_space_schedule_creation_space foreign key (space_id)
        references chat_space (id) on delete restrict,
    constraint ck_chat_space_schedule_creation_hash check (request_hash ~ '^[0-9a-f]{64}$')
);
create index idx_chat_space_schedule_creation_space on chat_space_schedule_creation (space_id);
comment on table chat_space_schedule_creation is '定时排期创建事实，排期删除后仍保留';
comment on column chat_space_schedule_creation.schedule_id is '无外键：排期删除后仍需保留创建事实，拒绝原请求重放；首次创建分配的随机排期标识';
comment on column chat_space_schedule_creation.actor_user_id is '创建账号标识';
comment on column chat_space_schedule_creation.space_id is '所属空间标识';
comment on column chat_space_schedule_creation.request_key is '账号在空间内的创建幂等键';
comment on column chat_space_schedule_creation.request_hash is '原始创建草稿序列化后的 SHA-256 十六进制摘要';
comment on column chat_space_schedule_creation.deleted_at is '排期删除时间，空表示未删除';
comment on column chat_space_schedule_creation.created_at is '创建时间';
comment on column chat_space_schedule_creation.updated_at is '更新时间';

create table chat_space_schedule (
    id              bigint          not null check (id > 0),
    space_id        bigint          not null check (space_id > 0),
    title           varchar(256)    not null,
    message         text            not null,
    enabled         boolean         not null,
    trigger         jsonb           not null,
    time_zone       text            not null,
    owner_user_id   bigint          not null check (owner_user_id > 0),
    version         bigint          not null default 1,
    target_kind     varchar(16)     not null,
    group_id        bigint check (group_id > 0),
    agent_id        bigint          not null check (agent_id > 0),
    environment_id  bigint check (environment_id > 0),
    workspace_mode  varchar(16),
    cwd             text,
    session_id      bigint check (session_id > 0),
    thread_id       bigint check (thread_id > 0),
    created_at      timestamptz(3)  not null default current_timestamp,
    updated_at      timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_schedule primary key (id),
    constraint fk_chat_space_schedule_space foreign key (space_id)
        references chat_space (id) on delete restrict,
    constraint fk_chat_space_schedule_owner foreign key (owner_user_id)
        references studio_user (id) on delete restrict,
    constraint fk_chat_space_schedule_group foreign key (space_id, group_id)
        references chat_space_group (space_id, id) on delete restrict,
    constraint fk_chat_space_schedule_agent foreign key (agent_id)
        references agent (id) on delete restrict,
    constraint fk_chat_space_schedule_environment foreign key (environment_id)
        references environment (id) on delete restrict,
    constraint fk_chat_space_schedule_session_placement foreign key (space_id, session_id)
        references chat_space_session (space_id, session_id) on delete restrict,
    constraint fk_chat_space_schedule_thread foreign key (session_id, thread_id)
        references harness_thread (session_id, id) on delete restrict,
    constraint ck_chat_space_schedule_title check (btrim(title) <> ''),
    constraint ck_chat_space_schedule_trigger_object check (jsonb_typeof(trigger) = 'object'),
    constraint ck_chat_space_schedule_time_zone_nonblank check (btrim(time_zone) <> ''),
    constraint ck_chat_space_schedule_version check (version > 0),
    constraint ck_chat_space_schedule_target check (
        (target_kind = 'NEW_SESSION' and workspace_mode is not null
            and environment_id is not null and session_id is null and thread_id is null
            and ((workspace_mode = 'MANAGED' and cwd is null)
                or (workspace_mode = 'EXISTING' and cwd is not null and btrim(cwd) <> ''))) or
        (target_kind in ('CONTINUE', 'BRANCH') and workspace_mode is null
            and environment_id is null and cwd is null
            and group_id is null and session_id is not null and thread_id is not null)
    )
);

create index idx_chat_space_schedule_space on chat_space_schedule (space_id, id);
create index idx_chat_space_schedule_owner on chat_space_schedule (owner_user_id, id);
create index idx_chat_space_schedule_agent on chat_space_schedule (agent_id, id);
create index idx_chat_space_schedule_environment on chat_space_schedule (environment_id, id);
create index idx_chat_space_schedule_group on chat_space_schedule (space_id, group_id);
create index idx_chat_space_schedule_source_session
    on chat_space_schedule (session_id, space_id);

comment on table chat_space_schedule is '空间定时任务配置及自动执行身份';
comment on column chat_space_schedule.id is '定时排期唯一标识';
comment on column chat_space_schedule.space_id is '所属 ChatSpace';
comment on column chat_space_schedule.title is '排期标题';
comment on column chat_space_schedule.message is '触发时提交的指令正文';
comment on column chat_space_schedule.enabled is '是否启用（空间归档或账号停用时不改此位）';
comment on column chat_space_schedule.trigger is '一次性或重复触发规则';
comment on column chat_space_schedule.time_zone is 'IANA 时区 ID';
comment on column chat_space_schedule.owner_user_id is '创建者账号；不依赖成员关系，以便移除成员后暂停任务仍可保留';
comment on column chat_space_schedule.version is '配置版本，从 1 开始';
comment on column chat_space_schedule.target_kind is '目标类型：NEW_SESSION、BRANCH 或 CONTINUE';
comment on column chat_space_schedule.group_id is '`NEW_SESSION` 目标分组（其余模式必空）';
comment on column chat_space_schedule.agent_id is '执行所用的 Agent ID（三种模式均必填）';
comment on column chat_space_schedule.environment_id is '`NEW_SESSION` 绑定环境（其余模式必空）';
comment on column chat_space_schedule.workspace_mode is '`NEW_SESSION` 工作区模式：MANAGED 或 EXISTING（其余模式必空）';
comment on column chat_space_schedule.cwd is '`NEW_SESSION` 且 `workspace_mode = EXISTING` 时的用户绝对目录（其余模式及 MANAGED 必空）';
comment on column chat_space_schedule.session_id is '`CONTINUE` / `BRANCH` 目标会话 ID（`NEW_SESSION` 必空）';
comment on column chat_space_schedule.thread_id is '`CONTINUE` / `BRANCH` 目标线程 ID（`NEW_SESSION` 必空）';
comment on column chat_space_schedule.created_at is '创建时间';
comment on column chat_space_schedule.updated_at is '更新时间';

create table chat_space_schedule_run (
    id                bigint          not null check (id > 0),
    schedule_id       bigint          not null check (schedule_id > 0),
    actor_user_id     bigint          not null check (actor_user_id > 0),
    occurrence_key    text            not null,
    scheduled_at      timestamptz(3)  not null,
    started_at        timestamptz(3),
    outcome           varchar(16)     not null,
    reason            text,
    output_thread_id  bigint check (output_thread_id > 0),
    created_at        timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_schedule_run primary key (id),
    constraint uk_chat_space_schedule_run_occurrence unique (schedule_id, occurrence_key),
    constraint fk_chat_space_schedule_run_schedule foreign key (schedule_id)
        references chat_space_schedule (id) on delete cascade,
    constraint fk_chat_space_schedule_run_actor foreign key (actor_user_id)
        references studio_user (id) on delete restrict,
    constraint fk_chat_space_schedule_run_output foreign key (output_thread_id)
        references harness_thread (id) on delete set null,
    constraint ck_chat_space_schedule_run_outcome check (outcome in ('SUBMITTED', 'SKIPPED', 'NOT_SUBMITTED'))
);

create index idx_chat_space_schedule_run_page
    on chat_space_schedule_run (schedule_id, scheduled_at desc, id desc);
create index idx_chat_space_schedule_run_output on chat_space_schedule_run (output_thread_id)
    where output_thread_id is not null;

comment on table chat_space_schedule_run is '定时任务触发记录；每个任务只保留最近写入的 100 条，任务删除时级联删除';
comment on column chat_space_schedule_run.id is '单次运行记录唯一标识';
comment on column chat_space_schedule_run.schedule_id is '删除排期时一并删除提交记录';
comment on column chat_space_schedule_run.actor_user_id is '本次手动运行或定时触发的任务创建者账号';
comment on column chat_space_schedule_run.occurrence_key is '自动触发按排期时刻去重；手动触发按发起账号和请求键去重';
comment on column chat_space_schedule_run.scheduled_at is '计划触发时刻';
comment on column chat_space_schedule_run.started_at is '实际开始处理时刻';
comment on column chat_space_schedule_run.outcome is '提交结局：`SUBMITTED`、`SKIPPED` 或 `NOT_SUBMITTED`';
comment on column chat_space_schedule_run.reason is '跳过或未提交的稳定原因码';
comment on column chat_space_schedule_run.output_thread_id is '成功提交后可选的产出 Thread；删除产出时清空链接';
comment on column chat_space_schedule_run.created_at is '创建时间';

create table chat_space_thread_operation (
    thread_id     bigint         not null check (thread_id > 0),
    operation_id  bigint         not null check (operation_id > 0),
    space_id      bigint         not null check (space_id > 0),
    kind          varchar(32)    not null,
    actor_user_id bigint         not null check (actor_user_id > 0),
    created_at    timestamptz(3) not null default current_timestamp,
    updated_at    timestamptz(3) not null default current_timestamp,
    constraint pk_chat_space_thread_operation primary key (thread_id),
    constraint fk_chat_space_thread_operation_thread foreign key (thread_id)
        references harness_thread (id) on delete cascade,
    constraint fk_chat_space_thread_operation_space foreign key (space_id)
        references chat_space (id) on delete cascade,
    constraint fk_chat_space_thread_operation_actor foreign key (actor_user_id)
        references studio_user (id) on delete restrict,
    constraint ck_chat_space_thread_operation_kind check (
        kind in ('WORKSPACE_REBUILD', 'WORKSPACE_MERGE')
    )
);

create index idx_chat_space_thread_operation_operation
    on chat_space_thread_operation (operation_id);
create index idx_chat_space_thread_operation_space on chat_space_thread_operation (space_id);
comment on index idx_chat_space_thread_operation_space is '删除空间时查找占用行';

comment on table chat_space_thread_operation is '公开 Thread 的持久操作占用：行存在即排他，跨事务宿主操作期间不持有数据库锁；多行共用 operation_id 支持后续合并同时占用来源与目标';
comment on column chat_space_thread_operation.thread_id is '被占用的公开根 Thread ID；主键保证同一 Thread 同时只属于一个未释放操作';
comment on column chat_space_thread_operation.operation_id is '无外键：一次操作实例的 ID，无独立操作父表；同次多目标占用共享该值并按其删除释放，无操作行即未占用';
comment on column chat_space_thread_operation.space_id is '操作所属 ChatSpace；空间删除时释放残留占用';
comment on column chat_space_thread_operation.kind is '占用操作类型：WORKSPACE_REBUILD 基线重建、WORKSPACE_MERGE 工作区合并';
comment on column chat_space_thread_operation.actor_user_id is '发起并授权本次占用的账号 ID';
comment on column chat_space_thread_operation.created_at is '占用创建时间（毫秒精度）';
comment on column chat_space_thread_operation.updated_at is '占用最近一次创建或接管时间（毫秒精度）';

create table chat_space_merge (
    id                    bigint          not null check (id > 0),
    space_id              bigint          not null check (space_id > 0),
    session_id            bigint          not null check (session_id > 0),
    actor_user_id         bigint          not null check (actor_user_id > 0),
    idempotency_key       uuid            not null,
    request_hash          char(64)        not null,
    source_thread_id      bigint          not null check (source_thread_id > 0),
    target_thread_id      bigint          not null check (target_thread_id > 0),
    source_head_entry_id  bigint          not null check (source_head_entry_id > 0),
    target_head_entry_id  bigint          not null check (target_head_entry_id > 0),
    source_commit         varchar(64),
    target_before         varchar(64),
    target_after          varchar(64),
    agent_id              bigint          not null check (agent_id > 0),
    instructions          text            not null,
    status                varchar(16)     not null,
    control_id            bigint check (control_id > 0),
    prepare_attempt       integer         not null default 0,
    reason                varchar(128),
    created_at            timestamptz(3)  not null default current_timestamp,
    updated_at            timestamptz(3)  not null default current_timestamp,
    constraint pk_chat_space_merge primary key (id),
    constraint uk_chat_space_merge_request unique (space_id, idempotency_key),
    constraint fk_chat_space_merge_space foreign key (space_id)
        references chat_space (id) on delete cascade,
    constraint fk_chat_space_merge_actor foreign key (actor_user_id)
        references studio_user (id) on delete restrict,
    constraint fk_chat_space_merge_source_thread foreign key (session_id, source_thread_id)
        references harness_thread (session_id, id) on delete cascade,
    constraint fk_chat_space_merge_target_thread foreign key (session_id, target_thread_id)
        references harness_thread (session_id, id) on delete cascade,
    constraint ck_chat_space_merge_source_distinct check (source_thread_id <> target_thread_id),
    constraint ck_chat_space_merge_request_hash check (request_hash ~ '^[0-9a-f]{64}$'),
    constraint ck_chat_space_merge_source_sha check (
        source_commit is null or source_commit ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
    ),
    constraint ck_chat_space_merge_before_sha check (
        target_before is null or target_before ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
    ),
    constraint ck_chat_space_merge_after_sha check (
        target_after is null or target_after ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'
    ),
    constraint ck_chat_space_merge_instructions check (btrim(instructions) <> ''),
    constraint ck_chat_space_merge_attempt check (prepare_attempt >= 0),
    constraint ck_chat_space_merge_reason_code check (
        reason is null or reason ~ '^[A-Z0-9]+(_[A-Z0-9]+)*$'
    ),
    constraint ck_chat_space_merge_status check (
        (status = 'PREPARING' and control_id is null and target_after is null and reason is null)
        or (status = 'EXECUTING' and control_id is not null and source_commit is not null
            and target_before is not null and target_after is null and reason is null)
        or (status = 'COMPLETED' and control_id is not null and source_commit is not null
            and target_before is not null and reason is null)
        or (status in ('STOPPED', 'FAILED') and reason is not null)
    )
);

create index idx_chat_space_merge_session_source
    on chat_space_merge (session_id, source_thread_id);
create index idx_chat_space_merge_session_target
    on chat_space_merge (session_id, target_thread_id);

comment on table chat_space_merge is '托管会话内由目标 Agent 执行的工作区合并：固定用户起点、真实宿主快照版本、控制引用与执行结局；不表示来源已全部采纳';
comment on column chat_space_merge.id is '合并操作 ID，同时作为 chat_space_thread_operation.operation_id';
comment on column chat_space_merge.space_id is '所属 ChatSpace ID';
comment on column chat_space_merge.session_id is '合并所属托管 Session ID；复合外键同时绑定来源与目标 Thread 所属 Session';
comment on column chat_space_merge.actor_user_id is '发起合并的账号 ID';
comment on column chat_space_merge.idempotency_key is '创建请求 Idempotency-Key UUID，同一空间内唯一';
comment on column chat_space_merge.request_hash is '规范化合并请求参数的 64 位小写十六进制 SHA-256 摘要';
comment on column chat_space_merge.source_thread_id is '来源公开根 Thread ID；与 session_id 组成外键，Thread 深删时级联清理本记录';
comment on column chat_space_merge.target_thread_id is '目标公开根 Thread ID；与 session_id 组成外键，Thread 深删时级联清理本记录';
comment on column chat_space_merge.source_head_entry_id is '无外键：用户确认的来源 head Entry ID，可为 TURN_END、STOP、SETTINGS、通知或 ROOT；固定材料历史切点';
comment on column chat_space_merge.target_head_entry_id is '无外键：用户确认的目标 head Entry ID，可为非 TURN_END；首次派发必须匹配';
comment on column chat_space_merge.source_commit is '准入后在事务外通过 HostWorkspace.snapshot 固定的来源真实文件提交';
comment on column chat_space_merge.target_before is '准入后在事务外通过 HostWorkspace.snapshot 固定的目标合并前真实文件提交';
comment on column chat_space_merge.target_after is '合并结束时目标自身路径末次可用检查点提交；无可靠提交时为空';
comment on column chat_space_merge.agent_id is '无外键：准入锁内确认的目标分支选定 Agent ID；Agent 删除不抹除执行参数快照';
comment on column chat_space_merge.instructions is '用户合并要求原文，非空白且最多 8192 UTF-16 字符';
comment on column chat_space_merge.status is '执行状态：PREPARING、EXECUTING、COMPLETED、STOPPED 或 FAILED';
comment on column chat_space_merge.control_id is '无外键：已接纳合并的控制引用 ID（跨续作回合保持不变），未派发时为空';
comment on column chat_space_merge.prepare_attempt is 'PREPARING 阶段临时失败的已有次数；用于有界重试并在超限后落 FAILED';
comment on column chat_space_merge.reason is '稳定大写结局原因码；STOPPED/FAILED 必填，不保存内部异常原文';
comment on column chat_space_merge.created_at is '创建时间（毫秒精度）';
comment on column chat_space_merge.updated_at is '最后更新时间（毫秒精度），原地更新时同步维护';
