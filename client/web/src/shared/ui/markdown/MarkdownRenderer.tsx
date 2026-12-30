import { isValidElement, memo, useMemo, type ComponentProps, type ReactNode } from 'react'
import ReactMarkdown, { defaultUrlTransform, type Components } from 'react-markdown'
import { unified } from 'unified'
import remarkParse from 'remark-parse'
import remarkGfm from 'remark-gfm'
import remarkMath from 'remark-math'
import rehypeKatex from 'rehype-katex'
import rehypeHighlight from 'rehype-highlight'
import { CodeBlock } from '@/shared/ui/markdown/CodeBlock'
import { MarkdownTable } from '@/shared/ui/markdown/MarkdownTable'
import { VizBlock } from '@/shared/ui/markdown/VizBlock'
import { MarkdownSegmentSourceContext } from '@/shared/ui/markdown/markdown-table-source'
import { ResourceUri } from '@/shared/ui/markdown/ResourceUri'
import { splitMarkdownSegments } from '@/shared/ui/markdown/split-markdown-segments'
import 'katex/dist/katex.min.css'
import 'highlight.js/styles/github-dark.min.css'
import './markdown.css'

export type MarkdownTone = 'default' | 'muted'

type ReactMarkdownProps = ComponentProps<typeof ReactMarkdown>
type RehypePlugins = NonNullable<ReactMarkdownProps['rehypePlugins']>

/**
 * 最小 hast 结构：只为把 raw 节点转成安全 span，不引入新依赖，
 * 也不做任何 XML/HTML 解析。
 */
interface HastNode {
  type: string
  value?: string
  tagName?: string
  properties?: Record<string, unknown>
  children?: HastNode[]
}

/** 只把 type=raw 节点替换为 span.md-raw-text（子文本节点保留原始字符串），其余节点原样递归。 */
function convertRawTextNodes(node: HastNode): void {
  if (!Array.isArray(node.children)) {
    return
  }
  node.children = node.children.map((child) => {
    if (child.type === 'raw' && typeof child.value === 'string') {
      return {
        type: 'element',
        tagName: 'span',
        properties: { className: ['md-raw-text'] },
        children: [{ type: 'text', value: child.value }],
      }
    }
    convertRawTextNodes(child)
    return child
  })
}

const REHYPE_RAW_TEXT_SPAN = (() => (tree: HastNode) => {
  convertRawTextNodes(tree)
}) as unknown as RehypePlugins[number]

const REMARK_PLUGINS: NonNullable<ReactMarkdownProps['remarkPlugins']> = [remarkGfm, remarkMath]
const REFERENCE_PARSER = unified().use(remarkParse).use(REMARK_PLUGINS).freeze()
const REHYPE_PLUGINS: RehypePlugins = [
  [rehypeKatex, { throwOnError: false, strict: 'ignore', output: 'html' }],
  rehypeHighlight,
]
const REHYPE_PLUGINS_PRESERVING_RAW_TEXT: RehypePlugins = [...REHYPE_PLUGINS, REHYPE_RAW_TEXT_SPAN]
const MARKDOWN_COMPONENTS = createMarkdownComponents()

function transformMarkdownUrl(url: string): string | undefined {
  return url.startsWith('resource:') ? url : defaultUrlTransform(url)
}

/**
 * 单段 markdown：content 不变则跳过 re-parse（流式时前缀段不再重复解析）。
 * 表格复制按钮需要本段原文来切 offset，因此把 content 一并作为段源上下文下发。
 */
const MarkdownSegmentView = memo(
  function MarkdownSegmentView({
    content,
    preserveRawText,
  }: {
    content: string
    preserveRawText: boolean
  }) {
    return (
      <MarkdownSegmentSourceContext.Provider value={content}>
        <ReactMarkdown
          remarkPlugins={REMARK_PLUGINS}
          rehypePlugins={preserveRawText ? REHYPE_PLUGINS_PRESERVING_RAW_TEXT : REHYPE_PLUGINS}
          components={MARKDOWN_COMPONENTS}
          urlTransform={transformMarkdownUrl}
        >
          {content}
        </ReactMarkdown>
      </MarkdownSegmentSourceContext.Provider>
    )
  },
  (prev, next) => prev.content === next.content && prev.preserveRawText === next.preserveRawText,
)

// 与渲染共用语法扩展，避免把公式、代码块里的同形文本或 GFM 脚注当成链接定义。
function referenceDefinitions(source: string) {
  if (!source.includes(']:')) return ''
  return REFERENCE_PARSER.parse(source).children.flatMap((node) => {
    if (node.type !== 'definition' || !node.position) return []
    return source.slice(node.position.start.offset, node.position.end.offset) + '\n\n'
  }).join('')
}

/**
 * 通用 Markdown 渲染器。
 * - 闭合图表 fence 拆成稳定兄弟节点
 * - md 段按 content memo，降低流式 token 全量 parse 成本
 * - preserveRawText：把 raw 节点渲染为安全 span.md-raw-text（保留原始换行），
 *   不解析/执行 HTML；默认 false，保持既有行为。
 */
export const MarkdownRenderer = memo(function MarkdownRenderer({
  content,
  className,
  tone = 'default',
  preserveRawText = false,
}: {
  content: string
  className?: string
  tone?: MarkdownTone
  preserveRawText?: boolean
}) {
  const text = content ?? ''
  const segments = splitMarkdownSegments(text)
  // 最后一张闭合图之前的段按原下标缓存定义；流式追加时只检查尾段。
  const last = segments.at(-1)
  const tail = last?.type === 'markdown' ? last.content : ''
  const prefix = text.slice(0, text.length - tail.length)
  const prefixDefinitions = useMemo(() => prefix.includes(']:')
    ? splitMarkdownSegments(prefix).map((part) => part.type === 'markdown' ? referenceDefinitions(part.content) : '')
    : [], [prefix])
  const tailDefinitions = prefix ? referenceDefinitions(tail) : ''
  if (!text.trim()) {
    return null
  }

  return (
    <div className={['md-root', tone === 'muted' ? 'md-tone-muted' : '', className].filter(Boolean).join(' ')}>
      {segments.map((segment, index) => {
        if (segment.type === 'viz') {
          return <VizBlock key={segment.key} syntax={segment.syntax} code={segment.content} />
        }
        if (!segment.content.trim()) {
          return null
        }
        let content = segment.content
        if (content.includes('[')) {
          // 保留本段（含引用块）定义的原始顺序。可能还有未闭合代码的尾段只前置，不追加。
          const before = prefixDefinitions.slice(0, index).join('')
          const after = segment === last ? '' : prefixDefinitions.slice(index + 1).join('') + tailDefinitions
          content = before + content + (after ? `\n\n${after}` : '')
        }
        return (
          <MarkdownSegmentView
            key={segment.key}
            content={content}
            preserveRawText={preserveRawText}
          />
        )
      })}
    </div>
  )
})

function createMarkdownComponents(): Components {
  return {
    table: MarkdownTable,
    a: ({ href, children }) => {
      if (href?.startsWith('resource:')) {
        return <ResourceUri uri={href} label={nodeText(children)} />
      }
      return (
        <a href={href} target="_blank" rel="noreferrer noopener">
          {children}
        </a>
      )
    },
    img: ({ src, alt }) => src?.startsWith('resource:')
      ? <ResourceUri uri={src} label={alt ?? undefined} image />
      : <img src={src} alt={alt ?? ''} />,
    code: ({ className, children }) => (
      <code className={['md-inline-code', className].filter(Boolean).join(' ')}>{children}</code>
    ),
    pre: ({ children }) => {
      if (!isValidElement<{ className?: string; children?: ReactNode }>(children)) return <pre>{children}</pre>
      const { className, children: body } = children.props
      return <CodeBlock source={nodeText(body).replace(/\n$/, '')} className={className}>{body}</CodeBlock>
    },
  }
}

function nodeText(node: ReactNode): string {
  if (node == null || typeof node === 'boolean') {
    return ''
  }
  if (typeof node === 'string' || typeof node === 'number') {
    return String(node)
  }
  if (Array.isArray(node)) {
    return node.map(nodeText).join('')
  }
  if (typeof node === 'object' && 'props' in node) {
    return nodeText((node as { props?: { children?: ReactNode } }).props?.children)
  }
  return ''
}
