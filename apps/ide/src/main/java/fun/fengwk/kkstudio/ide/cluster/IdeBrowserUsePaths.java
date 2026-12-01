package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.uri.UrlEncoding;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;

import java.util.UUID;

/** 事件节点 IDE 使用查询的内部 REST 路径与请求上限。 */
public final class IdeBrowserUsePaths {

  /** 认证单跳端点；不经过 owner 路由，eventNodeId 由客户端用 cluster_node 现在时解析。 */
  public static final String INTERNAL_PATH = "/internal/ide/browser-use";

  public static final String OPEN_ADMISSION_SEGMENT = "/open-admission";
  public static final String OPEN_ADMISSION_PATH = INTERNAL_PATH + OPEN_ADMISSION_SEGMENT;

  /** 请求与回执的硬上限；超出即 fail-closed。 */
  public static final int MAX_BODY_BYTES = 16 * 1024;

  /** 足以容纳 4096 个码点全部使用 JSON Unicode 转义的目录及固定元数据。 */
  public static final int MAX_OPEN_ADMISSION_BODY_BYTES = 64 * 1024;

  private IdeBrowserUsePaths() {}

  /** 精确意图 POST 的 canonical path。 */
  public static String intentPath() {
    return INTERNAL_PATH;
  }

  /** 已绑定使用证明 GET 的 canonical path（含固定顺序的 query）。 */
  public static String activeProofsPath(ConnectionIdentity identity, UUID browserSessionId) {
    return INTERNAL_PATH
        + "?eventNodeId="
        + encode(identity.eventNodeId())
        + "&connectionId="
        + encode(identity.connectionId())
        + "&browserSessionId="
        + encode(browserSessionId);
  }

  private static String encode(UUID value) {
    return UrlEncoding.encode(value.toString());
  }
}
