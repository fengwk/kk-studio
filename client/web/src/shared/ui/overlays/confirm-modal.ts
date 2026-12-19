export interface ConfirmModalState {
  title: string
  description: string
  confirmLabel?: string
  icon?: 'delete' | 'refresh' | 'archive'
  tone?: 'danger'
  error?: string | null
  onConfirm: () => void
}
