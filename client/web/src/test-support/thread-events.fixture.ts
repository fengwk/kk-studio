import { overlayThreadEvents, scanDurableEntries } from '@/features/thread/runtime/thread-timeline/thread-events'

/** 测试快照没有分步缓存，按页面的顺序投影历史和实时事件。 */
export function buildThreadEventTimeline({ entries, ...overlay }: Parameters<typeof overlayThreadEvents>[1] & {
  entries: Parameters<typeof scanDurableEntries>[0]
}) {
  return overlayThreadEvents(scanDurableEntries(entries), overlay)
}
