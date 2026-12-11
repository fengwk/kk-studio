import { Fragment } from 'react'
import { Check, ChevronLeft } from 'lucide-react'
import type { KeyboardEvent, ReactNode, RefObject } from 'react'
import type { SelectableItem } from '@/features/thread/runtime/thread-panel/composer-control-menus'
import type { ThreadComposerControlMenu } from '@/features/thread/runtime/thread-panel/ThreadComposerControls'

type ComposerControlMenuPanelKind = Exclude<ThreadComposerControlMenu, null> | 'permission'

/**
 * Anchored composer menus render Agent/model lists; the Footer reuses this listbox for permission choices.
 * variant 是 model 的第二级（带返回按钮）。
 *
 * 纯展示：键盘游标、查询与选中结果都由 {@link useComposerControlMenu} 持有；
 * 这里只把既成事实映射成 listbox，并把按键与指针原样上报。
 */
export function ComposerControlMenuPanel({
  menu,
  items,
  activeId,
  query,
  listLabel,
  backLabel,
  search,
  currentOf,
  listRef,
  searchRef,
  onQueryChange,
  onActiveIdChange,
  onSelect,
  onBack,
  onKeyDown,
  notice,
}: {
  menu: ComposerControlMenuPanelKind
  items: SelectableItem[]
  activeId: string
  query: string
  listLabel: string
  backLabel: string | null
  search: { label: string; placeholder: string } | null
  currentOf: (itemId: string) => boolean
  listRef: RefObject<HTMLUListElement | null>
  searchRef: RefObject<HTMLInputElement | null>
  onQueryChange: (query: string) => void
  onActiveIdChange: (id: string) => void
  onSelect: (id: string) => void
  onBack: () => void
  onKeyDown: (event: KeyboardEvent<HTMLElement>) => void
  notice?: ReactNode
}) {
  return (
    <div
      className={[
        'thread-composer-menu',
        menu === 'agent' ? 'agent' : menu === 'permission' ? 'permission' : 'model',
      ].join(' ')}
    >
      {backLabel == null ? null : (
        <button
          type="button"
          className="thread-composer-menu-back"
          onMouseDown={(event) => event.preventDefault()}
          onClick={onBack}
        >
          <ChevronLeft aria-hidden="true" />
          {backLabel}
        </button>
      )}
      {search == null ? null : (
        <input
          ref={searchRef}
          type="search"
          className="thread-composer-menu-search"
          value={query}
          aria-label={search.label}
          placeholder={search.placeholder}
          onChange={(event) => onQueryChange(event.target.value)}
          onKeyDown={onKeyDown}
        />
      )}
      {notice}
      <ul
        ref={listRef}
        role="listbox"
        tabIndex={-1}
        aria-label={listLabel}
        onKeyDown={onKeyDown}
      >
        {items.map((item, index) => {
          const active = item.id === activeId
          const current = currentOf(item.id)
          const startsGroup = item.group != null && item.group !== items[index - 1]?.group
          return (
            <Fragment key={item.id}>
              {startsGroup ? <li className="thread-composer-menu-group" role="presentation">{item.group}</li> : null}
              <li>
              <button
                type="button"
                role="option"
                aria-selected={active}
                aria-current={current ? 'true' : undefined}
                aria-disabled={item.disabled || undefined}
                disabled={item.disabled}
                className={active ? 'active' : undefined}
                onMouseMove={() => onActiveIdChange(item.id)}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => onSelect(item.id)}
              >
                <span className="thread-composer-menu-item-copy">
                  <span>{item.label}</span>
                  {item.detail ? <small>{item.detail}</small> : null}
                </span>
                {item.badge ? <small className="thread-composer-menu-badge">{item.badge}</small> : null}
                {current ? <Check aria-hidden="true" /> : null}
              </button>
              </li>
            </Fragment>
          )
        })}
      </ul>
    </div>
  )
}
