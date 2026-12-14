import './Switch.css'

export interface SwitchProps {
  id?: string
  checked: boolean
  onChange: (next: boolean) => void
  /** 开关没有可见文本，必须提供无障碍名称。 */
  label: string
  disabled?: boolean
  /** 开关作用的说明文案，读屏随名称一起播报。 */
  'aria-describedby'?: string
}

/** 共享开关：原生 button + role="switch"，Space/Enter 切换，焦点环由全局规则提供。 */
export function Switch({
  id,
  checked,
  onChange,
  label,
  disabled,
  'aria-describedby': ariaDescribedBy,
}: SwitchProps) {
  return (
    <button
      id={id}
      type="button"
      role="switch"
      className="ui-switch"
      aria-checked={checked}
      aria-label={label}
      aria-describedby={ariaDescribedBy}
      disabled={disabled}
      onClick={() => onChange(!checked)}
    >
      <span className="ui-switch-thumb" aria-hidden="true" />
    </button>
  )
}
