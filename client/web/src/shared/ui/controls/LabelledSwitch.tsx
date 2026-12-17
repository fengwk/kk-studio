import { useId } from 'react'
import { Switch, type SwitchProps } from './Switch'
import './LabelledSwitch.css'

export type LabelledSwitchProps = Pick<SwitchProps, 'checked' | 'onChange'> & {
  label: string
  accessibleName?: string
}

export function LabelledSwitch({ label, accessibleName = label, ...props }: LabelledSwitchProps) {
  const id = useId()
  return <div className="ui-labelled-switch">
    <label htmlFor={id}>{label}</label>
    <Switch id={id} label={accessibleName} {...props} />
  </div>
}
