/**
 * 全局键盘处理的统一优先级守卫。
 *
 * 各全局/面板级 keydown handler 必须遵循以下优先级，避免低优先级作用域
 * 抢走本应属于高优先级作用域的按键：
 *
 *   Modal/Lightbox/alertdialog > interaction/menu > focused Event > focused Pane Composer
 *
 * - `hasBlockingModal`：Modal/alertdialog/lightbox 拥有自己的 Escape 语义；
 *   任何全局 handler（Composer 焦点恢复、AppShell 导航、
 *   interaction panel）都必须在存在更高优先级 overlay 时让路。
 */
const BLOCKING_MODAL_SELECTOR =
  '.modal-backdrop, [aria-modal="true"], [role="alertdialog"]'

export function hasBlockingModal(root: ParentNode = document): boolean {
  return root.querySelector(BLOCKING_MODAL_SELECTOR) != null
}

function isInsideBlockingModal(element: Element): boolean {
  return element.closest(BLOCKING_MODAL_SELECTOR) != null
}

/**
 * 当前全局按键是否应让位于模态层：存在 blocking overlay，且目标元素不在其中时
 * 返回 true（面板自身的 handler 若位于 overlay 内部仍可继续处理）。
 */
export function shouldDeferToBlockingModal(target: Element | null): boolean {
  return hasBlockingModal() && (target == null || !isInsideBlockingModal(target))
}
