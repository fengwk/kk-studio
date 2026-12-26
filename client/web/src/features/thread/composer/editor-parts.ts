import {
  createPartId,
  partsKey,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import {
  ensureCaretSlots,
  isCaretSlot,
  isPillElement,
  slotLogicalText,
} from '@/features/thread/composer/caret-space'

/** 从 DOM 提取 ordered parts：text 节点 -> text part，pill span -> attachment part。 */
export function extractPartsFromEditor(root: HTMLElement): ComposerPart[] {
  const parts: ComposerPart[] = []
  const pushText = (text: string): void => {
    if (text.length === 0) {
      return
    }
    const previous = parts[parts.length - 1]
    if (previous?.type === 'text') {
      parts[parts.length - 1] = { ...previous, text: previous.text + text }
      return
    }
    parts.push({ type: 'text', partId: createPartId(), text })
  }
  for (const node of Array.from(root.childNodes)) {
    if (isCaretSlot(node)) {
      // Slot 不是 part：只取其中真正输入的文本，占位被丢弃。
      pushText(slotLogicalText(node))
      continue
    }
    if (node.nodeType === Node.TEXT_NODE) {
      pushText(node.textContent ?? '')
      continue
    }
    if (isPillElement(node)) {
      const partId = node.getAttribute('data-part-id') ?? createPartId()
      const localId = node.getAttribute('data-local-id') ?? ''
      const filename = node.getAttribute('data-filename') ?? ''
      if (!localId) {
        continue
      }
      parts.push({
        type: 'attachment',
        partId,
        localId,
        filename,
      })
    }
  }
  return parts
}

export function extractPartsKeyFromEditor(root: HTMLElement): string {
  return partsKey(extractPartsFromEditor(root))
}

export type PillPart = Exclude<ComposerPart, { type: 'text' }>

/** 创建 pill span（contenteditable=false；携带 part identity 与引用属性）。 */
export function createPillElement(root: HTMLElement, part: PillPart): HTMLSpanElement {
  const pill = root.ownerDocument.createElement('span')
  pill.className = 'composer-pill'
  pill.contentEditable = 'false'
  pill.dataset.partId = part.partId
  pill.dataset.partType = part.type
  pill.dataset.localId = part.localId
  pill.dataset.filename = part.filename
  pill.textContent = `[${part.filename}]`
  return pill
}

/** 用 parts 重建 editor 内容（外部同步时使用；会丢失光标位置）。 */
export function renderPartsToEditor(root: HTMLElement, parts: ComposerPart[]): void {
  root.replaceChildren()
  for (const part of parts) {
    if (part.type === 'text') {
      root.appendChild(root.ownerDocument.createTextNode(part.text))
      continue
    }
    root.appendChild(createPillElement(root, part))
  }
  ensureCaretSlots(root)
}
