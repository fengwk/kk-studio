/**
 * 浏览器单应用 WebSocket 事件通道（{@code /ws/events}）。
 *
 * <p>连接建立后的第一帧（严格 JSON）：
 *
 * <pre>{@code
 * {"type":"connected","eventNodeId":"<canonical UUID>","connectionId":"<canonical UUID>","heartbeatIntervalMillis":"<positive decimal>"}
 * }</pre>
 *
 * <p>{@code connected} 的 {@code heartbeatIntervalMillis} 是服务端实际使用的文本 heartbeat
 * 间隔（字符串形式的正十进制，便于客户端按同一 canonical 规则校验）；客户端以它推导失联预算（连续若干个间隔没有合法帧即重连），不写死默认值。
 *
 * <p>客户端帧（严格 JSON，字段集精确）：
 *
 * <pre>{@code
 * {"type":"subscribe","resource":{"kind":"thread"|"canvas"|"thread-tree"|"workspace","id":"<canonical UUID>"}}
 * {"type":"subscribe","resource":{"kind":"interactions"|"environments"|"workspaces"}}
 * {"type":"unsubscribe","resource":{...}}
 * {"type":"refresh","resource":{"kind":"thread-tree","id":"<canonical UUID>"}}
 * {"type":"ide-use","browserSessionId":"<canonical UUID>","revision":"<positive decimal>","views":[{"environmentId":"<canonical UUID>","viewId":"<canonical UUID>","claimId":"<canonical UUID>","bindingEpoch":"<positive decimal>"}]}
 * }</pre>
 *
 * <p>{@code ide-use} 至多 64 项，viewId 唯一。已绑定项精确包含示例中的四个字段；pending 项把 bindingEpoch 换成 action 与该动作的输入：
 * create 可带 directory，resume 必须带 expectedDaemonInstanceId 和 expectedBindingEpoch，recover 必须带
 * originalClaimId、originalEventNodeId、originalConnectionId；预期实例可单独提供，也可与 epoch 一起提供，epoch 不可单独提供，
 * 围栏字段显式 null 非法。每个连接固定一个 browserSessionId；同 revision 相同内容幂等， 更高 revision 原子替换。ACK 的 intents 每项对应一条
 * pending；持续登记的相同意图保留初次接受的 intentRevision。
 *
 * <p>服务端帧：
 *
 * <pre>{@code
 * {"type":"subscribed","resource":{...},"cursor":"<canonical decimal>"}
 * {"type":"event","resource":{...},"name":"version"|"realtime"|"changed"|"revision"|"snapshot","data":{...},"cursor":"<optional canonical decimal>"}
 * {"type":"resync","resource":{...}}
 * {"type":"snapshot-ref","resource":{"kind":"thread","id":"<canonical UUID>"},"version":"<canonical decimal>"}
 * {"type":"snapshot-ref","resource":{"kind":"thread-tree","id":"<canonical UUID>"}}
 * {"type":"heartbeat"}
 * {"type":"ide-use-accepted","revision":"<positive decimal>","intents":[{"viewId":"<canonical UUID>","claimId":"<canonical UUID>","intentRevision":"<positive decimal>"}]}
 * {"type":"error","code":"<string>","message":"<string>","resource"?:{...}}
 * }</pre>
 *
 * <p>{@code subscribed} 的 {@code cursor} 是订阅建立瞬间的 durable cursor（Thread version / Canvas
 * revision）；该 cursor 之后的事件保证送达，之前的由客户端随后拉取的 snapshot 覆盖。thread-tree 使用无 cursor 的 {@code snapshot}
 * 事件，{@code data} 固定为 {@code {nodes:[HarnessThreadTreeNodeDTO]}} 完整小快照；变化由服务端按执行根串行投影并合并尾随更新。每个本地
 * thread-tree 订阅登记后都强制请求当前完整快照，事件帧在 {@code subscribed} ack 帧之后才发送。{@code refresh} 只允许对当前连接已订阅的
 * thread-tree 资源使用，不改变引用计数；不支持的资源回 {@code INVALID_REFRESH_RESOURCE}，未订阅资源回 {@code
 * RESOURCE_NOT_SUBSCRIBED}。 快照投影或投递失败回资源级 {@code TREE_SNAPSHOT_FAILED}，不自动 resync 重试。Workspace 的
 * {@code threads} 事件携带 {@code {change:"threads",treeVersion,thread}}，只投递指定公开 Thread 的当前投影；Thread
 * 状态刷新本身不递增结构版本。文件夹、Session/Canvas 资源标题及 placement 等树结构变更，在 workspace 写事务中递增 {@code
 * treeVersion}，提交后发送带新版本的 {@code tree} 提示；Thread 改名和状态变化使用其行版本及 {@code threads} 摘要，不递增结构版本。无 ID 的
 * {@code workspaces} 资源按连接用户隔离；成员加入或移除，以及标题、归档和默认值变更提交后，向受影响的成员发送 {@code changed} 事件， {@code data}
 * 仅含 {@code {change:"workspaces"}}。零成员空间创建不触发列表事件。
 *
 * <p>受保护帧在有界 FIFO 的队首重新核验当前登录及资源资格，核验期间仍计入帧数与字节预算。成员移除后仅撤销匹配空间的订阅与尚未提交给传输的帧；已知资源回 {@code
 * RESOURCE_NOT_FOUND}。待办的根提示单独裁决，不撤销全局待办订阅。
 *
 * <p>{@code snapshot-ref} 表示该资源的权威快照本身超出本连接单帧 UTF-8 预算，正文不在 wire 上：它与 {@code event}
 * 一样是该资源的逻辑交付（订阅仍有效），客户端必须回读权威 HTTP 事实。Thread 的 {@code version} 是顶层字段，取 快照的真实 DTO version（canonical
 * 非负十进制）而非合成 cursor；执行树不带 {@code version}。单帧放不下不等于发送积压，
 * 物理连接与其他资源不受影响，可发送的后续快照照常投递；只有队列帧数或待发字节总量越界才是真实过载。
 *
 * <p>非法帧（{@code INVALID_FRAME}）或发送过载 （{@code BACKPRESSURE}）时发送连接级 error 帧并关闭连接；未知资源只回资源级 {@code
 * RESOURCE_NOT_FOUND} 并保持连接。{@code ide-use} 冲突回连接级 {@code IDE_USE_REJECTED} 并保持连接。服务端每 15 秒发送原生
 * ping，45 秒没有有效 pong 即撤销该连接的 IDE 使用证明并关闭连接。
 */
package fun.fengwk.kkstudio.web.events;
