export interface AskUserOption {
  label: string
  description?: string
  recommended?: boolean
}

export interface AskUserQuestion {
  question: string
  multiple?: boolean
  options?: AskUserOption[]
  nativeId?: string
  allowOther?: boolean
  secret?: boolean
}

export interface AskUserQuestionnaire {
  questions: AskUserQuestion[]
}

export interface QuestionDraft {
  selectedLabels: string[]
  customText: string
}

export type NativeAnswers = Record<string, { selected?: string[]; text?: string }>

export interface Submission {
  id: string
  answers: string[][] | NativeAnswers | null // null 表示拒答
  status: 'submitting' | 'retryable' | 'readonly' | 'conflict'
  localAnswerRequestId?: string | null
}

export interface InteractionDraft {
  questionDrafts: Record<number, QuestionDraft>
  submission?: Submission
  error?: string
}
