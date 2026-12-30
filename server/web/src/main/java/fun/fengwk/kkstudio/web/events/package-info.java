/**
 * 浏览器在 {@code /ws/client} 的明文 Mux 会话打开 {@code events} 流。每条消息由 u32 大端 UTF-8 字节长度定界，可跨 Mux DATA 帧。
 *
 * <p>流建立后的第一条消息（严格 JSON）：
 *
 * <pre>{@code
 * {"type":"connected","eventNodeId":"<canonical UUID>","connectionId":"<canonical UUID>","heartbeatIntervalMillis":"<positive decimal>"}
 * }</pre>
 *
 * <p>{@code connected} 的 {@code heartbeatIntervalMillis} 是服务端实际使用的应用 heartbeat
 * 间隔（字符串形式的正十进制，便于客户端按同一 canonical 规则校验）；客户端以它推导失联预算（连续若干个间隔没有合法帧即重连），不写死默认值。
 *
 * <p>客户端帧（严格 JSON，字段集精确）：
 *
 * <pre>{@code
 * {"type":"subscribe","resource":{"kind":"thread"|"thread-tree"|"chat-space"|"chat-space-tree","id":"<positive decimal>"}}
 * {"type":"subscribe","resource":{"kind":"thread","id":"<positive decimal>"},"afterEntryId":"<positive decimal>"}
 * {"type":"subscribe","resource":{"kind":"chat-space-tree","id":"<positive decimal>"},"afterTreeVersion":"<canonical decimal>"}
 * {"type":"subscribe","resource":{"kind":"thread-tree","id":"<positive decimal>"},"afterTreeCursor":"<lowercase SHA-256 hex>"}
 * {"type":"subscribe","resource":{"kind":"actor-threads"|"interactions"|"environments"|"chat-spaces"}}
 * {"type":"unsubscribe","resource":{...}}
 * {"type":"refresh","resource":{"kind":"thread"|"thread-tree","id":"<positive decimal>"}}
 * {"type":"ide-use","browserSessionId":"<canonical UUID>","revision":"<positive decimal>","publicKey":"<base64url>","views":[{"environmentId":"<positive decimal>","viewId":"<canonical UUID>","claimId":"<canonical UUID>","bindingEpoch":"<positive decimal>"}]}
 * {"type":"file-grant","mode":"upload","requestId":"<canonical UUID>","chatSpaceId":"<positive decimal>","publicKey":"<base64url>","environmentId":"<positive decimal>","cwd":"<string>","operationId":"<canonical UUID>","sessionId":"<positive decimal>","threadId":"<positive decimal>"}
 * {"type":"file-grant","mode":"read","requestId":"<canonical UUID>","chatSpaceId":"<positive decimal>","publicKey":"<base64url>","operationId":"<canonical UUID>","receiptId":"<positive decimal>"}
 * {"type":"p2p-offer","signalId":"<canonical UUID>","environmentId":"<positive decimal>","daemonInstanceId":"<canonical UUID>","publicKey":"<base64url>","offer":"<SDP>"}
 * }</pre>
 *
 * <p>{@code ide-use} 至多 64 项，viewId 唯一。已绑定项精确包含示例中的四个字段；pending 项把 bindingEpoch 换成 action 与该动作的输入：
 * create 可带 directory，resume 必须带 expectedDaemonInstanceId 和 expectedBindingEpoch，recover 必须带
 * originalClaimId、originalEventNodeId、originalConnectionId；预期实例可单独提供，也可与 epoch 一起提供，epoch 不可单独提供，
 * 围栏字段显式 null 非法。每个连接固定一个 browserSessionId；同 revision 相同内容幂等， 更高 revision 原子替换。ACK 的 intents 每项对应一条
 * pending；持续登记的相同意图保留初次接受的 intentRevision。
 *
 * <p>{@code file-grant} 的 upload 既有会话必须同时提供 sessionId 与 threadId，或只提供 createKey 作为创建预绑定；{@code
 * p2p-offer} 的 publicKey 是 32 字节公钥的无填充 base64url，offer 不超过单帧 16384 字节。
 *
 * <p>服务端帧：
 *
 * <pre>{@code
 * {"type":"subscribed","resource":{...},"cursor":"<resource cursor>"}
 * {"type":"event","resource":{...},"name":"snapshot"|"delta"|"realtime"|"changed","data":{...},"cursor"?:"<tree cursor>"}
 * {"type":"resync","resource":{...}}
 * {"type":"snapshot-ref","resource":{"kind":"thread","id":"<positive decimal>"},"version":"<canonical decimal>"}
 * {"type":"snapshot-ref","resource":{"kind":"thread-tree"|"chat-space-tree","id":"<positive decimal>"}}
 * {"type":"heartbeat"}
 * {"type":"ide-use-accepted","revision":"<positive decimal>","intents":[{"viewId":"<canonical UUID>","claimId":"<canonical UUID>","intentRevision":"<positive decimal>"}]}
 * {"type":"file-grant-result","requestId":"<canonical UUID>","grant":{"environmentId":"<positive decimal>","daemonInstanceId":"<string>","daemonPublicKey":"<base64url>","p2p":null|{"stunUrls":["<string>"]}}}
 * {"type":"file-grant-result","requestId":"<canonical UUID>","status":"DENIED"|"OFFLINE"|"EXPIRED"|"UNAVAILABLE"|"INVALID_METADATA"|"FAILED"}
 * {"type":"p2p-answer","signalId":"<canonical UUID>","answer":"<SDP>"}
 * {"type":"p2p-answer","signalId":"<canonical UUID>","failure":"<string>"}
 * {"type":"error","code":"<string>","message":"<string>","resource"?:{...}}
 * }</pre>
 *
 * <p>{@code subscribed} 的 {@code cursor} 是订阅建立时的资源游标：Thread 与提示型资源（actor-threads、interactions、
 * environments、chat-space、chat-spaces）固定为 {@code 0}；ChatSpace tree_version 是 canonical 十进制；
 * thread-tree cursor 是 actor-visible 完整 DTO 列表的 canonical JSON SHA-256 lowercase hex。事件名不含 {@code
 * version}： Thread 为 snapshot|realtime，提示型资源为 changed，两种树为 snapshot|delta。两种树的 event 必带前进后的
 * cursor；Thread 与提示型资源事件不带 cursor，realtime 的 data 是非数组 JSON 对象。actor-threads、environments、
 * chat-space、chat-spaces 的 changed data 为 {@code {}}，interactions 的 changed data 为 {@code
 * {"rootThreadId":"<positive decimal>"}}。
 *
 * <p>ChatSpace tree 与 thread-tree 的缓存恢复只从同一 actor/资源的精确基线派生聚合 delta；未知或已淘汰的基线返回 {@code
 * resync}。thread-tree snapshot event 的 {@code data} 固定为 {@code {nodes:[HarnessThreadTreeNodeDTO]}}
 * 并带顶层 cursor；delta event 的 data 精确为 {@code {fromCursor,nodes,removedThreadIds}}。ChatSpace tree
 * snapshot event 的 {@code data} 为完整 {@code ChatSpaceTreeDTO}，cursor 与 {@code treeVersion} 相等；delta
 * event 的 cursor 是当前 {@code treeVersion}，data 精确包含 {@code fromCursor}、{@code groups}、{@code
 * sessions}、{@code removedGroupIds} 与 {@code removedSessionIds}。缓存按 actor 与空间隔离且有界；unsubscribe
 * 会释放连接订阅基线， resubscribe 不带 cursor 会建立新 snapshot。Hub 在 ACK 后才释放激活前缓冲的通知，WebSocket 基线或补差帧顺序位于 ACK
 * 之后。
 *
 * <p>{@code refresh} 只允许对当前连接已订阅的 thread 与 thread-tree 使用，不改变引用计数；thread 强制请求完整权威快照， thread-tree
 * 强制发送当前 snapshot baseline。不支持的资源回 {@code INVALID_REFRESH_RESOURCE}，未订阅资源回 {@code
 * RESOURCE_NOT_SUBSCRIBED}。资源级错误还包括 {@code RESOURCE_NOT_FOUND}、{@code
 * THREAD_SNAPSHOT_FAILED}（Thread 权威快照无法生成或请求）与 {@code
 * TREE_SNAPSHOT_FAILED}（树快照投影或投递失败）；这些错误只影响对应资源，不自动 resync 重试，保留事件流。Chat Space 与 Chat Spaces
 * 事件作为提示，客户端回读权威空间端点。
 *
 * <p>受保护帧在有界 FIFO 的队首重新核验当前登录及资源资格，核验期间仍计入帧数与字节预算。成员移除后仅撤销匹配空间的订阅与尚未提交给传输的帧；已知资源回 {@code
 * RESOURCE_NOT_FOUND}。待办的根提示单独裁决，不撤销全局待办订阅。
 *
 * <p>{@code snapshot-ref} 表示该资源的权威快照本身超出本连接单帧 UTF-8 预算，正文不在 wire 上：它与 {@code event}
 * 一样是该资源的逻辑交付（订阅仍有效），客户端必须回读权威 HTTP 事实。Thread 的 {@code version} 是顶层字段，取快照的真实 DTO version（canonical
 * 非负十进制）而非合成 cursor；两种树不带 {@code version}。Thread 同一订阅的同版本只提示一次，正常快照或 unsubscribe
 * 清除去重记录。单帧放不下不等于发送积压，物理连接与其他资源不受影响，可发送的后续快照照常投递；只有队列帧数或待发字节总量越界才是真实过载。
 *
 * <p>非法帧返回 {@code INVALID_FRAME} 并终止事件流。发送积压或等待 Mux 发送超时以 {@code BACKPRESSURE}
 * 重置事件流；浏览器重连并重新订阅。未知资源与 {@code ide-use} 冲突只返回相应错误，保留事件流。底层连接由 Mux 保活。
 */
package fun.fengwk.kkstudio.web.events;
