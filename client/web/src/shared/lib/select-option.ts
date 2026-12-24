export interface OptionGroupInfo {
  id: string
  label: string
  ready?: boolean | null
}

export interface SelectOption {
  value: string
  label: string
  group?: OptionGroupInfo | null
  /** 触发器上显示的短文案；缺省时沿用 label。选项文案与可访问名始终是 label。 */
  triggerLabel?: string
  disabled?: boolean
}
