package fun.fengwk.kkstudio.plugin.comfyui;

/** 请求没有发出，因此 ComfyUI 不可能据此创建任务。 */
final class ComfyuiRequestNotSentException extends RuntimeException {

  ComfyuiRequestNotSentException(String message) {
    super(message);
  }
}
