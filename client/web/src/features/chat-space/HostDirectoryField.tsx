import { useEffect, useId, useRef, useState } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'
import { ArrowUp, Check, Folder, FolderOpen, HardDrive } from 'lucide-react'
import type { WorkspaceMode } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { browseHostDirectories } from './chat-space-api'
import { workspaceCapabilityQuery } from './queries'
import './host-directory.css'

const MAX_AUTOMATIC_DIRECTORY_PAGES = 10

function folderPrefix(input: string) {
  // Only Windows paths treat a backslash as a separator.
  const text = /^(?:[A-Za-z]:|\\\\)/.test(input) ? input.replaceAll('\\', '/') : input
  const last = text.lastIndexOf('/')
  if (last < 0 || !/^(?:\/|[A-Za-z]:\/)/.test(text)) return { path: undefined, prefix: text }
  const parent = text.slice(0, last)
  return { path: /^[A-Za-z]:$/.test(parent) ? parent + '/' : parent || '/', prefix: text.slice(last + 1) }
}

/** An inline completion field. Only the selected host can confirm a working directory. */
export function HostDirectoryField({ id, label, spaceId, environmentId, value, onChange, disabled }: {
  id: string; label: string; spaceId: string; environmentId?: string; value: string; onChange: (path: string) => void; disabled?: boolean
}) {
  const { t } = useI18n()
  const [typed, setDraft] = useState<string>()
  const draft = typed ?? value
  const [open, setOpen] = useState(false)
  const [active, setActive] = useState(-1)
  const field = useRef<HTMLDivElement>(null)
  const input = useRef<HTMLInputElement>(null)
  const list = useRef<HTMLUListElement>(null)
  const { path, prefix } = folderPrefix(draft)
  const editing = !!environmentId && !disabled
  const visible = open && editing
  // Suggestions take up real form space. Dismiss after a pointer click, never on pointerdown/blur:
  // shrinking a centered dialog between press and release would move the submit button out of the hit area.
  useEffect(() => {
    if (!visible) return
    const outside = (event: MouseEvent | KeyboardEvent) => {
      if (event instanceof KeyboardEvent && event.key !== 'Tab') return
      if (field.current && !event.composedPath().includes(field.current)) setOpen(false)
    }
    document.addEventListener('click', outside)
    document.addEventListener('keyup', outside)
    return () => { document.removeEventListener('click', outside); document.removeEventListener('keyup', outside) }
  }, [visible])
  const listing = useInfiniteQuery({
    queryKey: ['space-host-directories', spaceId, environmentId, path ?? null],
    enabled: editing && (open || (typed !== undefined && !!path && !prefix)),
    initialPageParam: null as { path: string; after: string } | null,
    // An unreachable host keeps the last confirmation; a host this space may no longer use confirms nothing.
    queryFn: context => dropDataOnRejection(signal =>
      browseHostDirectories(spaceId, environmentId!, context.pageParam ?? { path }, signal))(context),
    getNextPageParam: page => page.hasMore ? { path: page.path, after: page.directories[page.directories.length - 1]! } : undefined,
    gcTime: 0, retry: false,
  })
  const page = listing.data?.pages[0]
  const verified = page != null && path && !prefix ? page.path : undefined
  useEffect(() => {
    if (editing && typed !== undefined && (verified ?? '') !== value) onChange(verified ?? '')
  }, [editing, onChange, typed, value, verified])

  const folders = page ? listing.data!.pages.flatMap(part => part.directories)
    .filter(name => name.toLowerCase().startsWith(prefix.toLowerCase()))
    .map(name => ({ name, target: page.path.replace(/\/?$/, '/') + name, Icon: Folder })) : []
  const options = page && !prefix ? [
    { name: page.path, target: page.path, Icon: FolderOpen },
    ...(page.parent && page.parent !== page.path ? [{ name: '..', target: page.parent, Icon: ArrowUp }] : []),
    ...page.roots.filter(root => root !== page.path && root !== page.parent).map(root => ({ name: root, target: root, Icon: HardDrive })),
    ...folders,
  ] : folders
  const uniqueMatch = Boolean(prefix) && options.length === 1 && !listing.hasNextPage
  // Byte order can put whole pages before a match. After bounded auto-fetching, offer manual continuation.
  const seeking = visible && Boolean(prefix) && !folders.length && listing.hasNextPage && !listing.isError
    && (listing.data?.pages.length ?? 0) < MAX_AUTOMATIC_DIRECTORY_PAGES
  const { fetchNextPage, isFetchingNextPage } = listing
  useEffect(() => {
    if (seeking && !isFetchingNextPage) void fetchNextPage()
  }, [fetchNextPage, isFetchingNextPage, seeking])
  const selected = visible && active >= 0 && active < options.length ? active : -1
  useEffect(() => {
    if (selected >= 0) list.current?.children[selected]?.scrollIntoView?.({ block: 'nearest' })
  }, [selected])
  function update(text: string) {
    onChange('')
    setDraft(text)
    setActive(-1)
    setOpen(true)
  }
  function choose(target: string) {
    input.current?.focus()
    const next = target.replace(/\/?$/, '/')
    if (next !== draft) update(next)
    else setOpen(false)
  }

  return <div className="host-folder-field" ref={field}>
    <div className="host-folder-input">
      <FolderOpen aria-hidden="true" />
      <TextInput ref={input} id={id} role="combobox" aria-label={label} required autoComplete="off" spellCheck={false}
        autoCapitalize="none" aria-autocomplete="list" aria-controls={visible ? id + '-options' : undefined}
        aria-expanded={visible} aria-activedescendant={selected >= 0 ? id + '-option-' + selected : undefined}
        disabled={!editing} value={draft} placeholder={t(environmentId ? 'chatSpace.chooseDirectory' : 'chatSpace.directoryNeedsHost')}
        invalid={editing && !visible && Boolean(typed) && !value && !listing.isFetching}
        aria-describedby={editing && !visible && typed && !value ? id + '-hint' : undefined}
        onFocus={() => setOpen(true)} onClick={() => setOpen(true)} onChange={event => update(event.target.value)}
        onKeyDown={event => {
          if (event.nativeEvent.isComposing || event.keyCode === 229) return
          if (event.key === 'Escape' && visible) {
            event.preventDefault(); event.stopPropagation(); setOpen(false)
          } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
            event.preventDefault(); setOpen(true)
            setActive(event.key === 'ArrowDown' ? Math.min(selected + 1, options.length - 1) : Math.max(selected - 1, 0))
          } else if (visible && (event.key === 'Enter' || (event.key === 'Tab' && !event.shiftKey && (selected >= 0 || uniqueMatch)))) {
            event.preventDefault()
            const match = selected >= 0 ? options[selected] : options.find(option => option.name === prefix) ?? options[0]
            if (match) choose(match.target)
            else if (path && prefix) choose(draft)
          }
        }} />
      {verified && verified === value && <Check className="host-folder-verified" aria-hidden="true" />}
    </div>
    {editing && !visible && typed && !value && <p className="host-folder-hint" id={id + '-hint'}>
      {t(listing.isFetching ? 'ai.common.loadingResources' : listing.isError ? 'chatSpace.directoryFailed' : 'chatSpace.chooseDirectory')}
    </p>}
    {visible && <div className="host-folder-completions">
      <ul ref={list} role="listbox" id={id + '-options'} aria-label={label}>
        {options.map(({ name, target, Icon }, index) => <li role="option" key={target} id={id + '-option-' + index}
          aria-selected={selected === index} title={target} onMouseDown={event => event.preventDefault()} onClick={() => choose(target)}>
          <Icon aria-hidden="true" /><span>{name}</span>
        </li>)}
      </ul>
      {(listing.isPending || seeking) && <LoadingIndicator size="sm" className="host-folder-loading" label={t('ai.common.loadingResources')} />}
      {listing.isError ? <div className="host-folder-feedback" role="alert">{t('chatSpace.directoryFailed')}
        <Button size="compact" variant="secondary" onClick={() => void (listing.isFetchNextPageError ? listing.fetchNextPage() : listing.refetch())}>{t('shared.retry')}</Button>
      </div> : seeking ? null : listing.hasNextPage ? <Button variant="secondary" size="compact" disabled={listing.isFetchingNextPage}
        onClick={() => void listing.fetchNextPage()}>{t('chatSpace.loadFolders')}</Button>
        : listing.isSuccess && !folders.length && <p role="status">{t(prefix ? 'chatSpace.noMatches' : 'chatSpace.noSubfolders')}</p>}
    </div>}
  </div>
}

/** Shared MANAGED/EXISTING selector: managed sends no path, existing requires a host-confirmed absolute path. */
export function WorkspaceDirectoryFields({ spaceId, environmentId, directoryEnvironmentId = environmentId, resetKey, workspaceMode, cwd, disabled, onChange }: {
  spaceId: string
  environmentId: string
  directoryEnvironmentId?: string
  resetKey?: string | number
  workspaceMode?: WorkspaceMode
  cwd: string
  disabled?: boolean
  onChange: (next: { workspaceMode: WorkspaceMode; cwd: string }) => void
}) {
  const { t } = useI18n()
  const id = useId()
  const capability = useQuery(workspaceCapabilityQuery(spaceId, environmentId))
  const unsupported = capability.isSuccess && !capability.data.available

  return <div className="workspace-directory-fields">
    <div className="workspace-directory-field">
      <FieldLabel htmlFor={`${id}-mode`} required>{t('chatSpace.workspaceMode')}</FieldLabel>
      <Select id={`${id}-mode`} aria-label={t('chatSpace.workspaceMode')} required value={workspaceMode ?? ''}
        disabled={disabled || !environmentId} placeholder={t('chatSpace.workspaceModePlaceholder')}
        options={[
          { value: 'MANAGED', label: t('chatSpace.workspaceManaged'), disabled: unsupported },
          { value: 'EXISTING', label: t('chatSpace.workspaceExisting') },
        ]}
        onChange={value => onChange({ workspaceMode: value as WorkspaceMode, cwd })} />
      {unsupported && <p className="chat-space-space-hint" role="status">{t('chatSpace.workspaceManagedUnavailable')}</p>}
      {capability.isError && <p className="chat-space-space-hint" role="status">{t('chatSpace.workspaceCapabilityFailed')}</p>}
    </div>
    {workspaceMode === 'EXISTING' && <div className="workspace-directory-field">
      <FieldLabel htmlFor={`${id}-cwd`} required>{t('chatSpace.scheduleCwd')}</FieldLabel>
      <HostDirectoryField key={`${environmentId}:${resetKey ?? ''}`} id={`${id}-cwd`} label={t('chatSpace.scheduleCwd')} spaceId={spaceId}
        environmentId={directoryEnvironmentId || undefined} value={cwd} disabled={disabled || !directoryEnvironmentId}
        onChange={nextCwd => onChange({ workspaceMode: 'EXISTING', cwd: nextCwd })} />
    </div>}
  </div>
}
