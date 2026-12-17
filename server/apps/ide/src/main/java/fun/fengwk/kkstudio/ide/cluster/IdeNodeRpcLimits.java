package fun.fengwk.kkstudio.ide.cluster;

/** Payload limits for node-routed IDE metadata and browser-use operations. */
public final class IdeNodeRpcLimits {

  public static final int MAX_METADATA_REQUEST_BYTES = 16 * 1024;
  public static final int MAX_PROOF_REQUEST_BYTES = 16 * 1024;
  public static final int MAX_METADATA_RESPONSE_BYTES = 64 * 1024;
  public static final int MAX_PROOF_RESPONSE_BYTES = 64 * 1024;
  public static final int MAX_ADMISSION_REQUEST_BYTES = 64 * 1024;

  private IdeNodeRpcLimits() {}
}
