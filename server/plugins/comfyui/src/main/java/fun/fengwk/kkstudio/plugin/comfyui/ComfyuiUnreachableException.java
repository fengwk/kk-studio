package fun.fengwk.kkstudio.plugin.comfyui;

/** 没能与 ComfyUI 建立连接，稍后可能恢复。 */
final class ComfyuiUnreachableException extends ComfyuiRequestNotSentException {

  ComfyuiUnreachableException(String message) {
    super(message);
  }
}
