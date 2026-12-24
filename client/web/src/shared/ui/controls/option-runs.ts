import type { OptionGroupInfo } from '@/shared/lib/select-option'

/** Preserve option indices: headings never enter keyboard navigation. */
export function optionRuns<T extends { group?: OptionGroupInfo | null }>(options: readonly T[]) {
  const runs: { group?: OptionGroupInfo | null; indices: number[] }[] = []
  options.forEach((option, index) => {
    const last = runs.at(-1)
    if (last && last.group?.id === option.group?.id) last.indices.push(index)
    else runs.push({ group: option.group, indices: [index] })
  })
  return runs
}
