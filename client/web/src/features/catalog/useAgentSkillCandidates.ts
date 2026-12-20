import { useCallback, useContext, useEffect, useRef, useState } from 'react'
import { AccountContext } from '@/features/account/account-context'
import { compareCodePoints } from '@/shared/lib/skill-name'
import {
  listEnvironmentSkills,
  type SkillItem,
} from '@/features/environment/local-resources'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'

export interface SkillCandidate {
  name: string
  description: string | null
}

export interface SkillCandidateSnapshot {
  items: SkillCandidate[]
  loading: boolean
  attempted: boolean
  failed: number
  total: number
}

const MAX_CONCURRENT_ENVIRONMENTS = 4
const ENVIRONMENT_SKILL_TIMEOUT_MS = 5_000
const TOTAL_SKILL_LOAD_BUDGET_MS = 15_000
const EXCLUDED_SKILL_STATUSES: ReadonlySet<string> = new Set(['missing', 'invalid', 'removed'])

export function isCandidateSkill(item: SkillItem): boolean {
  return typeof item.name === 'string'
    && item.name.trim() !== ''
    && !EXCLUDED_SKILL_STATUSES.has(item.status ?? '')
}

/** Merge by exact name; duplicate descriptions resolve deterministically so response order never leaks. */
export function mergeSkillCandidates(
  target: Map<string, SkillCandidate>,
  items: readonly SkillItem[],
): void {
  for (const item of items) {
    if (!isCandidateSkill(item)) {
      continue
    }
    const name = item.name.trim()
    const description = typeof item.description === 'string' && item.description.trim() !== ''
      ? item.description.trim()
      : null
    const existing = target.get(name)
    if (existing == null) {
      target.set(name, { name, description })
      continue
    }
    if (description !== null
      && (existing.description === null || compareCodePoints(description, existing.description) < 0)) {
      target.set(name, { name, description })
    }
  }
}

export function sortedSkillCandidates(
  candidates: ReadonlyMap<string, SkillCandidate>,
): SkillCandidate[] {
  return [...candidates.values()].sort((left, right) => compareCodePoints(left.name, right.name))
}

function loadEnvironmentSkills(
  environmentId: string,
  parentSignal: AbortSignal,
  timeoutMs: number,
): Promise<SkillItem[]> {
  return new Promise((resolve, reject) => {
    if (parentSignal.aborted) {
      reject(new DOMException('Aborted', 'AbortError'))
      return
    }
    const controller = new AbortController()
    let settled = false
    const finish = (complete: () => void) => {
      if (settled) {
        return
      }
      settled = true
      clearTimeout(timer)
      parentSignal.removeEventListener('abort', onAbort)
      complete()
    }
    const onAbort = () => {
      controller.abort()
      finish(() => reject(new DOMException('Aborted', 'AbortError')))
    }
    const timer = setTimeout(() => {
      controller.abort()
      finish(() => reject(new DOMException('Timeout', 'TimeoutError')))
    }, timeoutMs)
    parentSignal.addEventListener('abort', onAbort, { once: true })
    listEnvironmentSkills(environmentId, controller.signal).then(
      (items) => finish(() => resolve(items)),
      (error: unknown) => finish(() => reject(error)),
    )
  })
}

/**
 * Environment skill candidates for the Agent editor.
 *
 * Builtin Agents query every online Environment owned by the current user; Local Agents query
 * only their pinned Environment. A focus triggers one refresh; the first response renders
 * immediately, later responses merge into stable code-point order, and failures stay visible
 * without blocking manual entry.
 */
export function useAgentSkillCandidates(
  environments: readonly EnvironmentDTO[],
  localEnvironmentId?: string | null,
) {
  const account = useContext(AccountContext)
  const userId = account?.user?.id ?? null
  const scopeKey = localEnvironmentId === undefined ? 'builtin' : `local:${localEnvironmentId ?? ''}`
  const [snapshot, setSnapshot] = useState<SkillCandidateSnapshot>({
    items: [],
    loading: false, attempted: false, failed: 0, total: 0,
  })
  const generationRef = useRef(0)
  const controllerRef = useRef<AbortController | null>(null)
  const inFlightRef = useRef(false)
  const userIdRef = useRef(userId)
  const scopeRef = useRef(scopeKey)

  const abortCurrent = useCallback(() => {
    controllerRef.current?.abort()
    controllerRef.current = null
    inFlightRef.current = false
  }, [])

  useEffect(() => {
    if (userIdRef.current === userId && scopeRef.current === scopeKey) {
      return
    }
    userIdRef.current = userId
    scopeRef.current = scopeKey
    generationRef.current += 1
    abortCurrent()
    setSnapshot({ items: [], loading: false, attempted: false, failed: 0, total: 0 })
  }, [abortCurrent, scopeKey, userId])

  useEffect(() => () => {
    generationRef.current += 1
    abortCurrent()
  }, [abortCurrent])

  const refresh = useCallback(() => {
    if (inFlightRef.current) {
      return
    }
    const environmentIds = [...new Set(
      environments
        .filter((environment) => environment.ready
          && (localEnvironmentId === undefined || (localEnvironmentId !== '' && environment.id === localEnvironmentId)))
        .map((environment) => environment.id),
    )]
    const generation = generationRef.current
    if (environmentIds.length === 0) {
      setSnapshot((current) => ({
        items: current.items,
        loading: false,
        attempted: true,
        failed: 0,
        total: 0,
      }))
      return
    }
    const controller = new AbortController()
    controllerRef.current = controller
    inFlightRef.current = true
    const candidates = new Map<string, SkillCandidate>()
    let failed = 0
    let succeeded = 0
    let timedOut = false
    setSnapshot((current) => ({
      ...current,
      loading: true,
      attempted: true,
      failed: 0,
      total: environmentIds.length,
    }))
    const publish = (loading: boolean) => {
      if (generation !== generationRef.current) {
        return
      }
      setSnapshot({
        items: sortedSkillCandidates(candidates),
        loading,
        attempted: true,
        failed,
        total: environmentIds.length,
      })
    }
    const totalTimer = setTimeout(() => {
      timedOut = true
      controller.abort()
    }, TOTAL_SKILL_LOAD_BUDGET_MS)
    const queue = [...environmentIds]
    let nextIndex = 0
    const worker = async () => {
      while (nextIndex < queue.length && !controller.signal.aborted) {
        const environmentId = queue[nextIndex]!
        nextIndex += 1
        try {
          const items = await loadEnvironmentSkills(
            environmentId,
            controller.signal,
            ENVIRONMENT_SKILL_TIMEOUT_MS,
          )
          if (generation !== generationRef.current) {
            return
          }
          if (controller.signal.aborted && timedOut) {
            throw new Error('Total candidate budget exhausted')
          }
          mergeSkillCandidates(candidates, items)
          succeeded += 1
          publish(true)
        } catch {
          if (generation !== generationRef.current) {
            return
          }
          if (controller.signal.aborted && !timedOut) {
            return
          }
          failed += 1
          publish(true)
        }
      }
    }
    void Promise.all(
      Array.from({ length: Math.min(MAX_CONCURRENT_ENVIRONMENTS, queue.length) }, () => worker()),
    ).then(() => {
      clearTimeout(totalTimer)
      if (generation !== generationRef.current) {
        return
      }
      if (timedOut) {
        failed = Math.max(failed, environmentIds.length - succeeded)
      }
      inFlightRef.current = false
      controllerRef.current = null
      setSnapshot({
        items: sortedSkillCandidates(candidates),
        loading: false,
        attempted: true,
        failed,
        total: environmentIds.length,
      })
    })
  }, [environments, localEnvironmentId])

  return { snapshot, refresh }
}
