import type { JSONPath } from 'jsonc-parser'

export interface PluginSchemaEditor {
  /** 本地文件读取开始：父组件据此持有在途读取计数并阻止提交。 */
  onFileReadStart: () => void
  /** 本地文件读取结束：与 onFileReadStart 成对调用（同一 finally），不会漏报或重复。 */
  onFileReadEnd: () => void
  /** 写入普通值（boolean / string / enum）。 */
  onScalarChange: (path: JSONPath, value: unknown) => void
  /** 显式省略一个可选字段。 */
  onFieldRemove: (path: JSONPath) => void
  /** 写入字符串字段内容；validateJson 为真时先按严格 JSON 校验。 */
  onStringEdit: (path: JSONPath, fieldKey: string, text: string, validateJson: boolean) => void
  /** 丢弃某字段的局部草稿与错误。 */
  onFieldDraftDiscard: (fieldKey: string) => void
  onNumberDraftChange: (
    path: JSONPath,
    fieldKey: string,
    rawText: string,
    isInteger: boolean,
  ) => void
  onRawSnippetChange: (
    path: JSONPath,
    fieldKey: string,
    snippetText: string,
    expectedType: 'array' | 'object',
  ) => void
  /** 在数组末尾追加一个按 schema 构建的待填写条目。 */
  onArrayItemAppend: (path: JSONPath, value: unknown) => void
  /** 删除数组中的指定条目。 */
  onArrayItemRemove: (path: JSONPath, index: number) => void
}
