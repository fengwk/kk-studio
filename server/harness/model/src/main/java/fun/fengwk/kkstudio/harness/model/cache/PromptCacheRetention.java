package fun.fengwk.kkstudio.harness.model.cache;

/**
 * Provider 提示缓存的留存时长。
 *
 * <ul>
 *   <li>{@link #NONE}：不启用 Provider 端缓存，请求不携带 cache hint。
 *   <li>{@link #SHORT}：短留存（各 Provider 默认档位）。
 *   <li>{@link #LONG}：长留存；是否支持取决于供应商协议。
 * </ul>
 */
public enum PromptCacheRetention {
  NONE,
  SHORT,
  LONG
}
