package fun.fengwk.kkstudio.platform.plugin.resource;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;

import java.net.URI;
import java.util.UUID;

/**
 * Plugin 访问当前 Session Resource 与暂存远端媒体的受控端口。
 *
 * <p>这是 Plugin 与 Storage 之间唯一的窄接口，代替「把大媒体塞进 byte[]」或让 Plugin 自己颁发 URL：
 *
 * <ul>
 *   <li>{@link #resolveSessionResource(UUID, String)} 在签发输入前按执行上下文中的 Session 校验 {@code
 *       session_blob_ref}，只把该 Session 确实有权访问的 Resource 映射为受控短期 HTTPS 下载地址；
 *   <li>{@link #stageRemoteMedia} 把第三方或生成的媒体按有界流式写入全局 Blob 上传，返回 {@code blob-upload:<uploadId>}
 *       瞬态引用，交由统一的 ToolResult finalizer 与 Storage maintenance 完成校验、owner 转移或回收。
 * </ul>
 *
 * <p>实现必须固定禁用自动 redirect、要求每一跳都是 HTTPS、按 Backend 目的地策略校验全部 DNS 答案（私网地址仅在管理员显式放行时允许），并受
 * response/time/size budget 约束；媒体类型由声明族与实现自己的 MIME 嗅探共同校验，任何不满足约束的输入或输出都以 {@link
 * PluginResourceUnavailableException} 终结，绝不以占位引用、本地路径或第三方临时 URL 伪装成功。
 *
 * <p>当前部署没有绑定实现时，依赖媒体的 Tool 必须在发送请求前就确定性失败，不得消费额度后再失败。
 */
public interface PluginResourceGateway {

  /**
   * 把指定 Session 有权访问的规范 Resource URI 解析为受控短期 HTTPS 下载地址。
   *
   * <p>授权上下文由调用方**显式**给出（Tool invocation context 里冻结的 {@code sessionId}），实现只校验该 Session 的 {@code
   * session_blob_ref}，不查询任何 Harness 存储。因此本端口没有任何隐式调用者身份：拿不到 sessionId 的调用必须在发送请求前失败，而不是继承
   * 某个环境变量或线程局部状态。
   *
   * @param sessionId 本次调用所属会话；实现据此鉴权
   * @param resourceUri {@code resource://files/<uuid>} 形式的会话 Resource URI
   * @throws PluginResourceUnavailableException 会话缺失、当前 Session 无权访问、Resource 已删除或无法签发下载
   */
  URI resolveSessionResource(UUID sessionId, String resourceUri);

  /**
   * 把远端媒体有界流式暂存为全局 Blob 上传，返回 {@code blob-upload:<uploadId>} 瞬态引用。
   *
   * @param remoteUri 远端媒体地址；实现必须自行做 HTTPS、重定向与私有网络校验
   * @param family 调用方声明的媒体族；实现必须用 MIME 嗅探结果复核，不得只信声明
   * @param name 建议的规范文件名（不含扩展名推导）
   * @param beforeRequest 宿主调用代码提供的权威授权检查；实现在每一次真正出网（下载 GET 与预签名上传 PUT）的紧前都必须执行它，一旦抛出就不得发送那次请求
   * @throws PluginResourceUnavailableException 下载失败、超出预算或嗅探结果不属于声明族
   * @throws PluginCredentialUnavailableException {@code beforeRequest}
   *     判定当前授权不可用时原样抛出；实现不得包装或吞掉该类型，且须清理已 reserve 的上传与临时文件
   */
  ResourceRef stageRemoteMedia(
      URI remoteUri, PluginMediaFamily family, String name, Runnable beforeRequest);
}
