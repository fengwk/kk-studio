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
export type QuestionnaireAnswers = string[][] | NativeAnswers

export interface InteractionDraft {
  interactionId: string
  questionDrafts: Record<number, QuestionDraft>
  frozenSubmissionId?: string
  frozenAnswers?: QuestionnaireAnswers
  frozenDeclined?: boolean
  isSubmitting?: boolean
  error?: string | null
  isNonRecoverable?: boolean
}
