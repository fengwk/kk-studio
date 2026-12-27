import { DraftError } from '@/features/catalog/draft-error'
import { translate, type TranslationKey } from '@/shared/i18n'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import {
  inputLimits,
  type ModelPricingDTO,
  type ModelPricingRuleDTO,
  type ModelRateSetDTO,
} from '@/shared/api/generated/contracts'

export type PricingRateField = 'input' | 'output' | 'cacheRead' | 'cacheWrite' | 'reasoning'

export type PricingTtlRowIssue = 'invalidSeconds' | 'duplicateSeconds' | 'rateRequired'

/** TTL cache write prices stay editable as keyed rows so blank, duplicate and invalid seconds remain visible. */
export interface PricingTtlRow {
  draftKey: string
  seconds: string
  rate: string
}

interface PricingRatesDraft {
  input: string
  output: string
  cacheRead: string
  cacheWrite: string
  cacheWriteByTtl: PricingTtlRow[]
  /** An absent base reasoning rate follows output; a decimal string is an independent price. */
  reasoning: string | null | undefined
}

export interface PricingFactorsDraft {
  factor: string
  inputFactor: string
  outputFactor: string
  cacheReadFactor: string
  cacheWriteFactor: string
  reasoningFactor: string
}

interface InputRangeDraft {
  draftKey: string
  minInputTokens: string
  maxInputTokensExclusive: string
  rates: Partial<Record<PricingRateField, string | null>>
  cacheWriteTtlMode: 'inherit' | 'custom' | 'unpartitioned'
  cacheWriteByTtl: PricingTtlRow[]
}

interface ServiceTierDraft {
  draftKey: string
  serviceTier: string
  factors: PricingFactorsDraft
}

export interface TimePeriodDraft {
  draftKey: string
  weekdays: number[]
  start: string
  end: string
  timezone: string
  factors: PricingFactorsDraft
}

export interface PricingDefinitionDraft {
  base: PricingRatesDraft
  inputTokenRanges: InputRangeDraft[]
  serviceTiers: ServiceTierDraft[]
  timePeriods: TimePeriodDraft[]
}

export interface PricingChangeDraft {
  draftKey: string
  from: string
  definition: PricingDefinitionDraft
}

/** Stable editor keys remain local and are removed by normalizePricingDraft. */
export interface ModelPricingDraft {
  definition: PricingDefinitionDraft
  changes: PricingChangeDraft[]
}

type PricingDefinitionDTO = Pick<ModelPricingDTO, 'base' | 'rules'>


let draftKeySequence = 0

export function createPricingDraftKey(): string {
  draftKeySequence += 1
  return `pricing-draft-${draftKeySequence}`
}

function newFactors(rule?: ModelPricingRuleDTO): PricingFactorsDraft {
  return {
    factor: rule?.factor ?? '1',
    inputFactor: rule?.inputFactor ?? '',
    outputFactor: rule?.outputFactor ?? '',
    cacheReadFactor: rule?.cacheReadFactor ?? '',
    cacheWriteFactor: rule?.cacheWriteFactor ?? '',
    reasoningFactor: rule?.reasoningFactor ?? '',
  }
}

function emptyPricingRates(): PricingRatesDraft {
  return {
    input: '',
    output: '',
    cacheRead: '',
    cacheWrite: '',
    cacheWriteByTtl: [],
    reasoning: undefined,
  }
}

function emptyPricingDefinition(): PricingDefinitionDraft {
  return { base: emptyPricingRates(), inputTokenRanges: [], serviceTiers: [], timePeriods: [] }
}

export function emptyModelPricingDraft(): ModelPricingDraft {
  return { definition: emptyPricingDefinition(), changes: [] }
}

export function clonePricingDefinitionDraft(definition: PricingDefinitionDraft): PricingDefinitionDraft {
  return {
    base: { ...definition.base, cacheWriteByTtl: copyTtlRows(definition.base.cacheWriteByTtl) },
    inputTokenRanges: definition.inputTokenRanges.map((range) => ({
      ...range,
      draftKey: createPricingDraftKey(),
      rates: { ...range.rates },
      cacheWriteByTtl: copyTtlRows(range.cacheWriteByTtl),
    })),
    serviceTiers: definition.serviceTiers.map((tier) => ({
      ...tier, draftKey: createPricingDraftKey(), factors: { ...tier.factors },
    })),
    timePeriods: definition.timePeriods.map((period) => ({
      ...period, draftKey: createPricingDraftKey(), weekdays: [...period.weekdays], factors: { ...period.factors },
    })),
  }
}

function copyTtlRows(rows: PricingTtlRow[]): PricingTtlRow[] {
  return rows.map((row) => ({ ...row, draftKey: createPricingDraftKey() }))
}

/** Persisted `seconds -> rate` pairs become editable rows with independent stable keys. */
function importTtlRows(ttl: Record<string, string>): PricingTtlRow[] {
  return Object.entries(ttl).map(([seconds, rate]) => ({ draftKey: createPricingDraftKey(), seconds, rate }))
}

function cloneRates(rates: ModelRateSetDTO): PricingRatesDraft {
  return {
    input: rates.input,
    output: rates.output,
    cacheRead: rates.cacheRead,
    cacheWrite: rates.cacheWrite ?? '',
    cacheWriteByTtl: importTtlRows(rates.cacheWriteByTtl),
    reasoning: rates.reasoning,
  }
}

function cloneDefinition(pricing: PricingDefinitionDTO): PricingDefinitionDraft {
  const definition: PricingDefinitionDraft = {
    base: cloneRates(pricing.base),
    inputTokenRanges: [],
    serviceTiers: [],
    timePeriods: [],
  }
  for (const rule of pricing.rules) {
    if (rule.type === 'input_token_range') {
      if (rule.cacheWriteByTtl === null) {
        throw invalidPricing()
      }
      const ttl = rule.cacheWriteByTtl
      definition.inputTokenRanges.push({
        draftKey: createPricingDraftKey(),
        minInputTokens: String(rule.minInputTokens ?? ''),
        maxInputTokensExclusive: rule.maxInputTokensExclusive == null ? '' : String(rule.maxInputTokensExclusive),
        rates: {
          ...(rule.input !== undefined ? { input: rule.input } : {}),
          ...(rule.output !== undefined ? { output: rule.output } : {}),
          ...(rule.cacheRead !== undefined ? { cacheRead: rule.cacheRead } : {}),
          ...(rule.cacheWrite !== undefined ? { cacheWrite: rule.cacheWrite } : {}),
          ...(rule.reasoning !== undefined ? { reasoning: rule.reasoning } : {}),
        },
        cacheWriteTtlMode: ttl === undefined ? 'inherit' : Object.keys(ttl).length === 0 ? 'unpartitioned' : 'custom',
        cacheWriteByTtl: importTtlRows(ttl ?? {}),
      })
    } else if (rule.type === 'service_tier_multiplier') {
      definition.serviceTiers.push({
        draftKey: createPricingDraftKey(),
        serviceTier: rule.serviceTier ?? '',
        factors: newFactors(rule),
      })
    } else if (rule.type === 'time_multiplier') {
      definition.timePeriods.push({
        draftKey: createPricingDraftKey(),
        weekdays: [...(rule.weekdays ?? [])],
        start: rule.start ?? '',
        end: rule.end ?? '',
        timezone: rule.timezone ?? 'UTC',
        factors: newFactors(rule),
      })
    } else {
      throw invalidPricing()
    }
  }
  return definition
}

/** Read a full pricing definition into editor-safe, stable local keys. */
export function clonePricingDraft(pricing?: ModelPricingDTO | null): ModelPricingDraft {
  if (!pricing) return emptyModelPricingDraft()
  return {
    definition: cloneDefinition(pricing),
    changes: pricing.changes.map((change) => ({
      draftKey: createPricingDraftKey(),
      from: change.from,
      definition: cloneDefinition(change),
    })),
  }
}

export type PricingConflict = { group: 'inputTokenRanges' | 'serviceTiers' | 'timePeriods'; keys: string[] }

/** Row issues are keyed by draftKey so a row keeps its inline error while the user retypes seconds or the rate. */
export function findPricingTtlRowIssues(rows: PricingTtlRow[]): Record<string, PricingTtlRowIssue> {
  const secondsCounts = new Map<string, number>()
  for (const row of rows) {
    const seconds = row.seconds.trim()
    if (seconds) secondsCounts.set(seconds, (secondsCounts.get(seconds) ?? 0) + 1)
  }
  const issues: Record<string, PricingTtlRowIssue> = {}
  for (const row of rows) {
    const seconds = row.seconds.trim()
    if (!isCanonicalPositiveSigned64(seconds)) issues[row.draftKey] = 'invalidSeconds'
    else if ((secondsCounts.get(seconds) ?? 0) > 1) issues[row.draftKey] = 'duplicateSeconds'
    else if (!row.rate.trim()) issues[row.draftKey] = 'rateRequired'
  }
  return issues
}

const RANGE_RATE_FIELDS = ['input', 'output', 'cacheRead', 'cacheWrite'] as const

type RangeBoundsIssue = 'missingBounds' | 'nonIntegerBounds' | 'invalidBounds'

interface RangeBounds {
  /** Omitted bounds stay undefined because the wire omits them, while an explicit 0 is a real lower bound. */
  minInputTokens: number | undefined
  maxInputTokensExclusive: number | undefined
}

// ModelPricingRuleDTO 的边界是 Java Integer，不是 Long/JS safe integer。
const MAX_TOKEN_BOUND = 2147483647

function isValidTokenBound(value: number): boolean {
  return Number.isSafeInteger(value) && value <= MAX_TOKEN_BOUND
}

/**
 * Input-token bounds follow ModelPricingValidator, and issues are returned rather than thrown so that
 * live row feedback and saving read one parser instead of keeping two drifting copies of the rules.
 */
function parseRangeBounds(range: InputRangeDraft): { bounds: RangeBounds } | { issue: RangeBoundsIssue } {
  const min = range.minInputTokens.trim()
  const max = range.maxInputTokensExclusive.trim()
  if (!min && !max) return { issue: 'missingBounds' }
  if ((min && !/^(?:0|[1-9]\d*)$/.test(min)) || (max && !/^[1-9]\d*$/.test(max))) {
    return { issue: 'nonIntegerBounds' }
  }
  const minInputTokens = min ? Number(min) : undefined
  const maxInputTokensExclusive = max ? Number(max) : undefined
  if ((minInputTokens !== undefined && !isValidTokenBound(minInputTokens))
    || (maxInputTokensExclusive !== undefined && !isValidTokenBound(maxInputTokensExclusive))
    || (maxInputTokensExclusive !== undefined && (minInputTokens ?? 0) >= maxInputTokensExclusive)) {
    return { issue: 'invalidBounds' }
  }
  return { bounds: { minInputTokens, maxInputTokensExclusive } }
}

/** A range must override a fee rate, mirroring the server's "must override at least one fee rate". */
function rangeOverridesRate(range: InputRangeDraft): boolean {
  // A blank rate means inherit, so only a non-blank rate counts, and an explicit 0 does count.
  if (RANGE_RATE_FIELDS.some((field) => (range.rates[field] ?? '').trim() !== '')) return true
  // A declared TTL table overrides cache-write prices even when it is the empty "unpartitioned" table.
  if (range.cacheWriteTtlMode !== 'inherit') return true
  // Explicit `reasoning: null` follows the final output price and is still a declared override.
  const reasoning = range.rates.reasoning
  return reasoning === null || (reasoning ?? '').trim() !== ''
}

/**
 * Rows whose bounds already hold but which override no fee rate; exposed by draftKey for inline messages.
 * Incomplete bounds are still being typed, and the server too reports the boundary problem first.
 */
export function findPricingRangeOverrideIssues(definition: PricingDefinitionDraft): string[] {
  return definition.inputTokenRanges
    .filter((range) => 'bounds' in parseRangeBounds(range) && !rangeOverridesRate(range))
    .map((range) => range.draftKey)
}

function overlap(aStart: number, aEnd: number, bStart: number, bEnd: number): boolean {
  return aStart < bEnd && bStart < aEnd
}

function minuteOfDay(value: string): number | null {
  const match = /^(\d{2}):(\d{2})$/.exec(value)
  if (!match) return null
  const hour = Number(match[1])
  const minute = Number(match[2])
  if (hour === 24 && minute === 0) return 1440
  if (hour > 23 || minute > 59) return null
  return hour * 60 + minute
}

/** Live conflict checks only compare complete, parseable rows. */
export function findPricingConflicts(definition: PricingDefinitionDraft): PricingConflict[] {
  const conflicts: PricingConflict[] = []
  for (let left = 0; left < definition.inputTokenRanges.length; left++) {
    const a = definition.inputTokenRanges[left]!
    const aMinText = a.minInputTokens.trim()
    const aMaxText = a.maxInputTokensExclusive.trim()
    const aMin = aMinText ? Number(aMinText) : 0
    const aMax = aMaxText ? Number(aMaxText) : Number.POSITIVE_INFINITY
    if ((!aMinText && !aMaxText) || !isValidTokenBound(aMin) || aMin < 0
      || (aMaxText && (!isValidTokenBound(aMax) || aMin >= aMax))) continue
    for (let right = left + 1; right < definition.inputTokenRanges.length; right++) {
      const b = definition.inputTokenRanges[right]!
      const bMinText = b.minInputTokens.trim()
      const bMaxText = b.maxInputTokensExclusive.trim()
      const bMin = bMinText ? Number(bMinText) : 0
      const bMax = bMaxText ? Number(bMaxText) : Number.POSITIVE_INFINITY
      if ((!bMinText && !bMaxText) || !isValidTokenBound(bMin) || bMin < 0
        || (bMaxText && (!isValidTokenBound(bMax) || bMin >= bMax))) continue
      if (overlap(aMin, aMax, bMin, bMax)) {
        conflicts.push({ group: 'inputTokenRanges', keys: [a.draftKey, b.draftKey] })
      }
    }
  }
  for (let left = 0; left < definition.serviceTiers.length; left++) {
    const a = definition.serviceTiers[left]!
    const tier = a.serviceTier.trim()
    if (!tier) continue
    for (let right = left + 1; right < definition.serviceTiers.length; right++) {
      const b = definition.serviceTiers[right]!
      if (tier === b.serviceTier.trim()) conflicts.push({ group: 'serviceTiers', keys: [a.draftKey, b.draftKey] })
    }
  }
  for (let left = 0; left < definition.timePeriods.length; left++) {
    const a = definition.timePeriods[left]!
    const aStart = minuteOfDay(a.start)
    const aEnd = minuteOfDay(a.end)
    if (aStart == null || aEnd == null || aStart >= aEnd) continue
    for (let right = left + 1; right < definition.timePeriods.length; right++) {
      const b = definition.timePeriods[right]!
      if (a.timezone !== b.timezone) continue
      const bStart = minuteOfDay(b.start)
      const bEnd = minuteOfDay(b.end)
      if (bStart == null || bEnd == null || bStart >= bEnd) continue
      const aDays = a.weekdays.length ? a.weekdays : [1, 2, 3, 4, 5, 6, 7]
      const bDays = b.weekdays.length ? b.weekdays : [1, 2, 3, 4, 5, 6, 7]
      if (aDays.some((day) => bDays.includes(day)) && overlap(aStart, aEnd, bStart, bEnd)) {
        conflicts.push({ group: 'timePeriods', keys: [a.draftKey, b.draftKey] })
      }
    }
  }
  return conflicts
}

function validUtcDate(value: string): boolean {
  if (value.length !== 10 || value[4] !== '-' || value[7] !== '-') return false
  const parsed = new Date(`${value}T00:00:00Z`)
  return !Number.isNaN(parsed.valueOf()) && parsed.toISOString().slice(0, 10) === value
}

function invalidPricing(key: TranslationKey = 'ai.catalog.validation.pricing', values?: Record<string, string | number>): DraftError {
  return new DraftError('pricing', translate(key, values))
}

function normalizeDecimal(value: string, optional: boolean): string | null {
  const normalized = value.trim()
  if (!normalized && optional) return null
  if (!/^(?:0|[1-9]\d*)(?:\.\d+)?$/.test(normalized)) {
    throw invalidPricing()
  }
  const [integer, fraction = ''] = normalized.split('.')
  // 与 BigDecimal.precision 一致：整数与小数合计有效位数，不计前导零。
  const significant = (integer + fraction).replace(/^0+/, '')
  if (significant.length > inputLimits.pricingPrecision || fraction.length > inputLimits.pricingScale) {
    throw invalidPricing('ai.catalog.form.pricingRatePrecision', {
      precision: inputLimits.pricingPrecision, scale: inputLimits.pricingScale,
    })
  }
  return normalized
}

/** TTL rows serialize to wire `seconds -> rate` pairs; duplicates are rejected instead of silently collapsing. */
function normalizeTtlRows(rows: PricingTtlRow[]): Record<string, string> {
  const ttl: Record<string, string> = {}
  if (rows.length > inputLimits.pricingRules) throw invalidPricing('ai.catalog.form.pricingTtlLimit', { max: inputLimits.pricingRules })
  for (const row of rows) {
    const seconds = row.seconds.trim()
    if (!isCanonicalPositiveSigned64(seconds)) throw invalidPricing('ai.catalog.form.pricingTtlInvalid')
    if (Object.hasOwn(ttl, seconds)) throw invalidPricing('ai.catalog.form.pricingTtlDuplicate')
    const rate = row.rate.trim()
    if (!rate) throw invalidPricing('ai.catalog.form.pricingRateRequired')
    ttl[seconds] = normalizeDecimal(rate, false)!
  }
  return ttl
}

function normalizeBase(rates: PricingRatesDraft): ModelRateSetDTO {
  const input = normalizeDecimal(rates.input, false)!
  const output = normalizeDecimal(rates.output, false)!
  const cacheRead = normalizeDecimal(rates.cacheRead, false)!
  const cacheWrite = normalizeDecimal(rates.cacheWrite, true)
  const cacheWriteByTtl = normalizeTtlRows(rates.cacheWriteByTtl)
  const normalized: ModelRateSetDTO = {
    input, output, cacheRead, cacheWrite, cacheWriteByTtl,
  }
  if (rates.reasoning === null) normalized.reasoning = null
  else if (rates.reasoning !== undefined) {
    normalized.reasoning = normalizeDecimal(rates.reasoning, false)!
  }
  return normalized
}

function normalizeFactors(factors: PricingFactorsDraft): Pick<
  ModelPricingRuleDTO,
  'factor' | 'inputFactor' | 'outputFactor' | 'cacheReadFactor' | 'cacheWriteFactor' | 'reasoningFactor'
> {
  const factor = normalizeDecimal(factors.factor, false)!
  const output: ReturnType<typeof normalizeFactors> = { factor }
  for (const field of ['inputFactor', 'outputFactor', 'cacheReadFactor', 'cacheWriteFactor', 'reasoningFactor'] as const) {
    const value = normalizeDecimal(factors[field], true)
    if (value !== null && value !== factor) output[field] = value
  }
  return output
}

function normalizeRuleDefinition(definition: PricingDefinitionDraft): ModelPricingDTO['rules'] {
  if (definition.inputTokenRanges.length + definition.serviceTiers.length + definition.timePeriods.length > inputLimits.pricingRules) {
    throw invalidPricing('ai.catalog.form.pricingRuleLimit', { max: inputLimits.pricingRules })
  }
  if (findPricingConflicts(definition).length) throw invalidPricing()
  const ranges: ModelPricingRuleDTO[] = definition.inputTokenRanges.map((range) => {
    const parsed = parseRangeBounds(range)
    if ('issue' in parsed) throw invalidPricing()
    const { minInputTokens, maxInputTokensExclusive } = parsed.bounds
    const rule: ModelPricingRuleDTO = {
      type: 'input_token_range',
      ...(minInputTokens === undefined ? {} : { minInputTokens }),
      ...(maxInputTokensExclusive === undefined ? {} : { maxInputTokensExclusive }),
    }
    for (const field of RANGE_RATE_FIELDS) {
      const value = range.rates[field]
      if (value != null && value.trim() !== '') rule[field] = normalizeDecimal(value, false)
    }
    if (range.rates.reasoning === null) rule.reasoning = null
    else if (range.rates.reasoning != null && range.rates.reasoning.trim() !== '') {
      rule.reasoning = normalizeDecimal(range.rates.reasoning, false)
    }
    if (range.cacheWriteTtlMode === 'unpartitioned') rule.cacheWriteByTtl = {}
    if (range.cacheWriteTtlMode === 'custom') {
      if (range.cacheWriteByTtl.length === 0) throw invalidPricing()
      rule.cacheWriteByTtl = normalizeTtlRows(range.cacheWriteByTtl)
    }
    if (!rangeOverridesRate(range)) {
      throw invalidPricing('ai.catalog.form.pricingRangeOverrideRequired')
    }
    return rule
  })
  const serviceTiers = definition.serviceTiers.map((tier): ModelPricingRuleDTO => {
    const serviceTier = tier.serviceTier.trim()
    if (!serviceTier) throw invalidPricing()
    return {
      type: 'service_tier_multiplier', serviceTier,
      ...normalizeFactors(tier.factors),
    }
  })
  const timezones = new Set(definition.timePeriods.map((period) => period.timezone.trim()).filter(Boolean))
  if (timezones.size > 1) throw invalidPricing()
  const timePeriods = definition.timePeriods.map((period): ModelPricingRuleDTO => {
    const start = minuteOfDay(period.start)
    const end = minuteOfDay(period.end)
    if (start == null || end == null || start >= end) throw invalidPricing()
    if (!period.timezone.trim()) throw invalidPricing()
    try { new Intl.DateTimeFormat('en-US', { timeZone: period.timezone }) }
    catch { throw invalidPricing() }
    const weekdays = [...new Set(period.weekdays)].sort((a, b) => a - b)
    if (weekdays.some((day) => !Number.isInteger(day) || day < 1 || day > 7)) throw invalidPricing()
    return {
      type: 'time_multiplier',
      ...(weekdays.length ? { weekdays } : {}),
      start: period.start, end: period.end, timezone: period.timezone,
      ...normalizeFactors(period.factors),
    }
  })
  ranges.sort((left, right) => (left.minInputTokens ?? 0) - (right.minInputTokens ?? 0))
  serviceTiers.sort((left, right) => (left.serviceTier ?? '').localeCompare(right.serviceTier ?? ''))
  timePeriods.sort((left, right) => {
    return (left.weekdays?.[0] ?? 0) - (right.weekdays?.[0] ?? 0) || (left.start ?? '').localeCompare(right.start ?? '')
  })
  return [...ranges, ...serviceTiers, ...timePeriods]
}

function normalizeDefinition(definition: PricingDefinitionDraft): PricingDefinitionDTO {
  return { base: normalizeBase(definition.base), rules: normalizeRuleDefinition(definition) }
}

export function hasConfiguredPricing(draft: ModelPricingDraft): boolean {
  const rates = draft.definition.base
  const hasBaseRate = [rates.input, rates.output, rates.cacheRead, rates.cacheWrite].some((value) => value.trim() !== '')
    || rates.reasoning != null
    || rates.cacheWriteByTtl.length > 0
  return hasBaseRate || draft.definition.inputTokenRanges.length > 0 || draft.definition.serviceTiers.length > 0
    || draft.definition.timePeriods.length > 0 || draft.changes.length > 0
}

/** Validate a full local draft, flatten fixed groups, and strip all editor-only keys. */
export function normalizePricingDraft(draft: ModelPricingDraft): ModelPricingDTO | undefined {
  if (!hasConfiguredPricing(draft)) return undefined
  const definition = normalizeDefinition(draft.definition)
  const dates = new Set<string>()
  if (draft.changes.length > inputLimits.pricingRules) {
    throw invalidPricing('ai.catalog.form.pricingChangeLimit', { max: inputLimits.pricingRules })
  }
  const changes = draft.changes.map((change) => {
    if (!validUtcDate(change.from)) throw invalidPricing()
    if (dates.has(change.from)) throw invalidPricing('ai.catalog.form.pricingDuplicateDate')
    dates.add(change.from)
    return { from: change.from, ...normalizeDefinition(change.definition) }
  }).sort((left, right) => left.from.localeCompare(right.from))
  return { ...definition, changes }
}

/** Cross-midnight time rules are split so each DTO rule has one weekday/time interval. */
export function splitCrossMidnightPeriod(
  period: Omit<TimePeriodDraft, 'draftKey'>,
  createKey: () => string = createPricingDraftKey,
): TimePeriodDraft[] {
  const start = minuteOfDay(period.start)
  const end = minuteOfDay(period.end)
  if (start == null || end == null || start >= 1440 || start === end) throw invalidPricing()
  if (start < end) return [{ ...period, weekdays: [...period.weekdays], draftKey: createKey() }]
  if (end === 0) return [{ ...period, end: '24:00', weekdays: [...period.weekdays], draftKey: createKey() }]
  return [
    { ...period, end: '24:00', weekdays: [...period.weekdays], draftKey: createKey() },
    {
      ...period,
      start: '00:00',
      weekdays: period.weekdays.map((day) => day % 7 + 1).sort((left, right) => left - right),
      draftKey: createKey(),
    },
  ]
}
