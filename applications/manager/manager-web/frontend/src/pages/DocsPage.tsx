import { Fragment, ReactNode, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { LanguageSwitcher } from '../components/LanguageSwitcher';
import {
  DocsTocNode,
  getDocMarkdown,
  getDocsToc,
  listDocLeaves,
  resolveDocImage,
  resolveDocsLang,
} from '../docs/eeSources';
import { useRouter } from '../router';
import { getProductName } from '../utils/env';

/* ---------------- 轻量 Markdown → React 渲染 ----------------
 * 零依赖，覆盖本项目文档用到的语法：标题、段落、无序列表、围栏代码块、
 * 表格、图片、行内代码/加粗/链接、<占位符>。构建成 React 节点而不是
 * innerHTML，无 XSS 面；样式统一由 index.css 的 .docs-body 提供。
 * ---------------------------------------------------------- */

function headingAnchor(index: number): string {
  return `h-${index}`;
}

interface HeadingInfo {
  level: number;
  text: string;
  anchor: string;
}

type HeadingNode = HeadingInfo & { children: HeadingNode[] };

/** 将扁平标题列表按 level 嵌套为树，便于本页目录折叠 */
function nestHeadings(flat: HeadingInfo[]): HeadingNode[] {
  const roots: HeadingNode[] = [];
  const stack: HeadingNode[] = [];
  for (const h of flat) {
    const node: HeadingNode = { ...h, children: [] };
    while (stack.length && stack[stack.length - 1].level >= h.level) stack.pop();
    if (stack.length === 0) roots.push(node);
    else stack[stack.length - 1].children.push(node);
    stack.push(node);
  }
  return roots;
}

function collectHeadingAncestors(nodes: HeadingNode[], target: string, trail: string[] = []): string[] | null {
  for (const node of nodes) {
    const next = [...trail, node.anchor];
    if (node.anchor === target) return trail;
    const hit = collectHeadingAncestors(node.children, target, next);
    if (hit) return hit;
  }
  return null;
}

function allParentAnchors(nodes: HeadingNode[]): string[] {
  const out: string[] = [];
  const walk = (list: HeadingNode[]) => {
    for (const n of list) {
      if (n.children.length) {
        out.push(n.anchor);
        walk(n.children);
      }
    }
  };
  walk(nodes);
  return out;
}

function renderInline(
  text: string,
  keyPrefix: string,
  onInternalDoc?: (docPath: string) => void,
): ReactNode[] {
  const pattern = /(`[^`]+`|\*\*[^*]+\*\*|\[[^\]]+\]\([^)]+\)|<[^<>\s]+>)/g;
  const nodes: ReactNode[] = [];
  let last = 0;
  let i = 0;
  let m: RegExpExecArray | null;
  while ((m = pattern.exec(text)) !== null) {
    if (m.index > last) nodes.push(text.slice(last, m.index));
    const token = m[0];
    const key = `${keyPrefix}-i${i++}`;
    if (token.startsWith('`')) {
      nodes.push(<code key={key}>{token.slice(1, -1)}</code>);
    } else if (token.startsWith('**')) {
      nodes.push(<strong key={key}>{token.slice(2, -2)}</strong>);
    } else if (token.startsWith('[')) {
      const linkMatch = token.match(/^\[([^\]]+)\]\(([^)]+)\)$/);
      if (linkMatch) {
        const href = linkMatch[2];
        const isMd = /\.md(?:#.*)?$/i.test(href) && !/^(https?:|mailto:)/i.test(href);
        if (isMd && onInternalDoc) {
          const docPath = decodeURIComponent(href.replace(/#.*$/, '').replace(/^\.\//, ''));
          nodes.push(
            <a
              key={key}
              href={`#${docPath}`}
              onClick={(e) => {
                e.preventDefault();
                onInternalDoc(docPath);
              }}
            >
              {linkMatch[1]}
            </a>,
          );
        } else {
          nodes.push(
            <a key={key} href={href} target="_blank" rel="noreferrer">
              {linkMatch[1]}
            </a>,
          );
        }
      } else {
        nodes.push(token);
      }
    } else {
      nodes.push(<code key={key}>{token}</code>);
    }
    last = m.index + token.length;
  }
  if (last < text.length) nodes.push(text.slice(last));
  return nodes;
}

function MarkdownView({
  source,
  lang,
  docPath,
  onHeadings,
  onInternalDoc,
}: {
  source: string;
  lang: 'zh' | 'en';
  docPath: string;
  onHeadings?: (headings: HeadingInfo[]) => void;
  onInternalDoc?: (docPath: string) => void;
}) {
  const { blocks, headings } = useMemo(() => {
    // 去掉 UTF-8 BOM（部分文档首行带 \uFEFF，会导致 # 标题匹配失败）
    const lines = source.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').split('\n');
    const out: ReactNode[] = [];
    const nextHeadings: HeadingInfo[] = [];
    let i = 0;
    let k = 0;
    let headingIndex = 0;
    const nextKey = () => `b${k++}`;
    const inline = (text: string, prefix: string) => renderInline(text, prefix, onInternalDoc);

    while (i < lines.length) {
      const line = lines[i];

      if (line.trimStart().startsWith('```')) {
        const buf: string[] = [];
        i += 1;
        while (i < lines.length && !lines[i].trimStart().startsWith('```')) {
          buf.push(lines[i]);
          i += 1;
        }
        i += 1;
        out.push(
          <pre key={nextKey()}>
            <code>{buf.join('\n')}</code>
          </pre>,
        );
        continue;
      }

      if (/^\s*\|.*\|\s*$/.test(line) && i + 1 < lines.length && /^\s*\|[\s:|-]+\|\s*$/.test(lines[i + 1])) {
        const parseRow = (row: string) =>
          row.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
        const header = parseRow(line);
        i += 2;
        const rows: string[][] = [];
        while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) {
          rows.push(parseRow(lines[i]));
          i += 1;
        }
        out.push(
          <table key={nextKey()}>
            <thead>
              <tr>
                {header.map((cell, ci) => (
                  <th key={ci}>{inline(cell, `th${ci}`)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map((row, ri) => (
                <tr key={ri}>
                  {row.map((cell, ci) => (
                    <td key={ci}>{inline(cell, `td${ri}-${ci}`)}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>,
        );
        continue;
      }

      // 允许行首缩进（编号步骤下的截图常见 1～2 个空格）
      const imgMatch = line.match(/^\s*!\[([^\]]*)\]\(([^)]+)\)\s*$/);
      if (imgMatch) {
        const url = resolveDocImage(lang, docPath, imgMatch[2]);
        if (url) out.push(<img key={nextKey()} src={url} alt={imgMatch[1]} />);
        i += 1;
        continue;
      }

      const headMatch = line.match(/^(#{1,4})\s+(.*)$/);
      if (headMatch) {
        const level = headMatch[1].length;
        const content = inline(headMatch[2].trim(), `hd${i}`);
        const anchor = headingAnchor(headingIndex);
        if (level >= 2) nextHeadings.push({ level, text: headMatch[2].trim(), anchor });
        headingIndex += 1;
        out.push(
          level === 1 ? (
            <h1 key={nextKey()} id={anchor}>{content}</h1>
          ) : level === 2 ? (
            <h2 key={nextKey()} id={anchor}>{content}</h2>
          ) : level === 3 ? (
            <h3 key={nextKey()} id={anchor}>{content}</h3>
          ) : (
            <h4 key={nextKey()} id={anchor}>{content}</h4>
          ),
        );
        i += 1;
        continue;
      }

      // 水平分割线：--- / *** / ___（至少 3 个）
      if (/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(line)) {
        out.push(<hr key={nextKey()} />);
        i += 1;
        continue;
      }

      if (/^\s*-\s+/.test(line)) {
        const items: ReactNode[] = [];
        while (i < lines.length && /^\s*-\s+/.test(lines[i])) {
          items.push(
            <li key={`li${i}`}>{inline(lines[i].replace(/^\s*-\s+/, ''), `li${i}`)}</li>,
          );
          i += 1;
        }
        out.push(<ul key={nextKey()}>{items}</ul>);
        continue;
      }

      if (!line.trim()) {
        i += 1;
        continue;
      }

      out.push(<p key={nextKey()}>{inline(line.trim(), `p${i}`)}</p>);
      i += 1;
    }

    return { blocks: out, headings: nextHeadings };
  }, [source, lang, docPath, onInternalDoc]);

  useEffect(() => {
    onHeadings?.(headings);
  }, [headings, onHeadings]);

  return <>{blocks}</>;
}

function groupContainsPath(node: DocsTocNode, path: string): boolean {
  if (node.type === 'doc') return node.path === path;
  return node.children.some((child) => groupContainsPath(child, path));
}

function collectExpandedKeys(nodes: DocsTocNode[], activePath: string, prefix = ''): Set<string> {
  const keys = new Set<string>();
  nodes.forEach((node, idx) => {
    if (node.type !== 'group') return;
    const key = `${prefix}${idx}:${node.title}`;
    if (groupContainsPath(node, activePath)) {
      keys.add(key);
      collectExpandedKeys(node.children, activePath, `${key}/`).forEach((k) => keys.add(k));
    }
  });
  return keys;
}

function IconChevron({ expanded }: { expanded: boolean }) {
  return (
    <span className={`docs-toc-arrow ${expanded ? 'expanded' : ''}`} aria-hidden>
      <svg viewBox="0 0 24 24" fill="currentColor">
        <path d="M8 5l8 7-8 7V5z" />
      </svg>
    </span>
  );
}

function IconFolder({ open }: { open: boolean }) {
  return open ? (
    <svg className="docs-toc-icon" viewBox="0 0 48 48" fill="none" aria-hidden>
      <path d="M4 9V41L9 21H39.5V15C39.5 13.8954 38.6046 13 37.5 13H24L19 7H6C4.89543 7 4 7.89543 4 9Z" stroke="currentColor" strokeWidth="4" strokeLinecap="round" strokeLinejoin="round" />
      <path d="M40 41L44 21H8.8125L4 41H40Z" stroke="currentColor" strokeWidth="4" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  ) : (
    <svg className="docs-toc-icon" viewBox="0 0 48 48" fill="none" aria-hidden>
      <path d="M5 8C5 6.89543 5.89543 6 7 6H19L24 12H41C42.1046 12 43 12.8954 43 14V40C43 41.1046 42.1046 42 41 42H7C5.89543 42 5 41.1046 5 40V8Z" stroke="currentColor" strokeWidth="4" strokeLinejoin="round" />
      <path d="M43 22H5" stroke="currentColor" strokeWidth="4" strokeLinejoin="round" />
    </svg>
  );
}

function IconBook() {
  return (
    <svg className="docs-toc-icon docs-toc-icon--book" viewBox="0 0 48 48" fill="none" aria-hidden>
      <path d="M5 7H16C20.4183 7 24 10.5817 24 15V42C24 38.6863 21.3137 36 18 36H5V7Z" stroke="currentColor" strokeWidth="4" strokeLinejoin="round" />
      <path d="M43 7H32C27.5817 7 24 10.5817 24 15V42C24 38.6863 26.6863 36 30 36H43V7Z" stroke="currentColor" strokeWidth="4" strokeLinejoin="round" />
    </svg>
  );
}

function TocTree({
  nodes,
  depth,
  activePath,
  onSelect,
  expanded,
  onToggle,
  keyPrefix = '',
}: {
  nodes: DocsTocNode[];
  depth: number;
  activePath: string;
  onSelect: (path: string) => void;
  expanded: Set<string>;
  onToggle: (key: string) => void;
  keyPrefix?: string;
}) {
  return (
    <>
      {nodes.map((node, idx) => {
        if (node.type === 'group') {
          const key = `${keyPrefix}${idx}:${node.title}`;
          const isOpen = expanded.has(key);
          return (
            <Fragment key={key}>
              <button
                type="button"
                className="docs-toc-item docs-toc-item--dir"
                style={{ paddingLeft: `${depth * 0.85}rem` }}
                onClick={() => onToggle(key)}
                aria-expanded={isOpen}
                title={node.title}
              >
                <IconChevron expanded={isOpen} />
                <IconFolder open={isOpen} />
                <span className="docs-toc-title">{node.title}</span>
              </button>
              {isOpen && (
                <TocTree
                  nodes={node.children}
                  depth={depth + 1}
                  activePath={activePath}
                  onSelect={onSelect}
                  expanded={expanded}
                  onToggle={onToggle}
                  keyPrefix={`${key}/`}
                />
              )}
            </Fragment>
          );
        }

        const active = activePath === node.path;
        return (
          <button
            key={`d-${node.path}`}
            type="button"
            onClick={() => onSelect(node.path)}
            className={`docs-toc-item docs-toc-item--file ${active ? 'active' : ''}`}
            style={{ paddingLeft: `${depth * 0.85}rem` }}
            title={node.title}
          >
            <span className="docs-toc-file-indent" aria-hidden />
            <IconBook />
            <span className="docs-toc-title">{node.title}</span>
          </button>
        );
      })}
    </>
  );
}

function PageHeadingTree({
  nodes,
  activeAnchor,
  expanded,
  onToggle,
  onSelect,
}: {
  nodes: HeadingNode[];
  activeAnchor: string;
  expanded: Set<string>;
  onToggle: (anchor: string) => void;
  onSelect: (anchor: string) => void;
}) {
  return (
    <>
      {nodes.map((node) => {
        const hasChildren = node.children.length > 0;
        const isOpen = hasChildren && expanded.has(node.anchor);
        const levelClass =
          node.level === 2
            ? 'docs-heading-item--l2'
            : node.level === 3
              ? 'docs-heading-item--l3'
              : 'docs-heading-item--l4';
        return (
          <Fragment key={node.anchor}>
            <div
              className={`docs-heading-item ${levelClass} ${activeAnchor === node.anchor ? 'active' : ''}`}
              role="button"
              tabIndex={0}
              title={node.text}
              onClick={() => onSelect(node.anchor)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  onSelect(node.anchor);
                }
              }}
            >
              {hasChildren ? (
                <button
                  type="button"
                  className={`docs-heading-toggle ${isOpen ? 'expanded' : ''}`}
                  aria-label={isOpen ? '收起' : '展开'}
                  aria-expanded={isOpen}
                  onClick={(e) => {
                    e.stopPropagation();
                    onToggle(node.anchor);
                  }}
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2">
                    <polyline points="6 9 12 15 18 9" />
                  </svg>
                </button>
              ) : node.level >= 3 ? (
                <span className="docs-heading-bullet" aria-hidden>•</span>
              ) : (
                <span className="docs-heading-spacer" aria-hidden />
              )}
              <span className="docs-heading-text">{node.text}</span>
            </div>
            {hasChildren && isOpen && (
              <PageHeadingTree
                nodes={node.children}
                activeAnchor={activeAnchor}
                expanded={expanded}
                onToggle={onToggle}
                onSelect={onSelect}
              />
            )}
          </Fragment>
        );
      })}
    </>
  );
}

/* ---------------- 文档页 ---------------- */

export function DocsPage() {
  const { t, i18n } = useTranslation();
  const { params, navigate } = useRouter();
  const productName = getProductName();
  // 文档语言跟随管理面 i18n（中文→zh，其它→en）
  const lang = resolveDocsLang(i18n.language);

  const toc = useMemo(() => getDocsToc(lang), [lang]);
  const leaves = useMemo(() => listDocLeaves(toc), [toc]);
  const requestedRaw = params.get('doc');
  const requested = requestedRaw ? decodeURIComponent(requestedRaw) : null;
  const docPath =
    (requested && leaves.some((d) => d.path === requested) && requested) ||
    leaves[0]?.path ||
    '';

  const markdown = docPath ? getDocMarkdown(lang, docPath) : null;

  const [headings, setHeadings] = useState<HeadingInfo[]>([]);
  const [activeAnchor, setActiveAnchor] = useState('');
  const [expanded, setExpanded] = useState<Set<string>>(() => collectExpandedKeys(toc, docPath));
  const [headingExpanded, setHeadingExpanded] = useState<Set<string>>(new Set());
  const articleRef = useRef<HTMLElement | null>(null);
  const headingSpyRef = useRef<IntersectionObserver | null>(null);
  const headingTree = useMemo(() => nestHeadings(headings), [headings]);

  // 切换文档/语言时，自动展开通往当前文档的目录链
  useEffect(() => {
    setExpanded((prev) => {
      const next = new Set(prev);
      collectExpandedKeys(toc, docPath).forEach((k) => next.add(k));
      return next;
    });
  }, [toc, docPath]);

  // 文档缺失时 MarkdownView 不会挂载，需主动清空本页目录，避免残留上一篇标题
  useEffect(() => {
    if (markdown != null) return;
    setHeadings([]);
    setActiveAnchor('');
  }, [markdown, docPath, lang]);

  // 本页目录：新文档默认展开全部父级
  useEffect(() => {
    setHeadingExpanded(new Set(allParentAnchors(headingTree)));
  }, [headingTree]);

  // 滚动到某标题时，确保其父级展开
  useEffect(() => {
    if (!activeAnchor) return;
    const ancestors = collectHeadingAncestors(headingTree, activeAnchor);
    if (!ancestors?.length) return;
    setHeadingExpanded((prev) => {
      const next = new Set(prev);
      let changed = false;
      for (const a of ancestors) {
        if (!next.has(a)) {
          next.add(a);
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [activeAnchor, headingTree]);

  const toggleExpanded = (key: string) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const toggleHeadingExpanded = (anchor: string) => {
    setHeadingExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(anchor)) next.delete(anchor);
      else next.add(anchor);
      return next;
    });
  };

  const handleHeadings = (next: HeadingInfo[]) => {
    setHeadings((prev) =>
      prev.length === next.length &&
      prev.every((h, idx) => h.anchor === next[idx].anchor && h.text === next[idx].text)
        ? prev
        : next,
    );
  };

  const openDoc = (path: string) => {
    navigate(`/docs?lang=${lang}&doc=${encodeURIComponent(path)}`);
  };

  // URL 与当前语言/文档对齐；切换界面语言时跳到对应语言文档首页
  const urlLang = params.get('lang');
  useEffect(() => {
    if (leaves.length === 0) return;
    const docOk = Boolean(requested && leaves.some((d) => d.path === requested));
    if (urlLang === lang && docOk) return;
    // 语言已变或 doc 非法：回退到该语言目录第一篇
    const nextDoc = urlLang === lang && docOk ? requested! : leaves[0].path;
    navigate(`/docs?lang=${lang}&doc=${encodeURIComponent(nextDoc)}`, { replace: true });
  }, [lang, leaves, navigate, requested, urlLang]);

  useEffect(() => {
    setActiveAnchor('');
    const root = articleRef.current;
    if (!root || headings.length === 0) return;
    headingSpyRef.current?.disconnect();
    const observer = new IntersectionObserver(
      (entries) => {
        const visible = entries
          .filter((e) => e.isIntersecting)
          .sort((a, b) => a.boundingClientRect.top - b.boundingClientRect.top)[0];
        if (visible?.target.id) setActiveAnchor(visible.target.id);
      },
      { rootMargin: '-64px 0px -70% 0px', threshold: 0 },
    );
    for (const h of headings) {
      const el = root.querySelector(`#${CSS.escape(h.anchor)}`);
      if (el) observer.observe(el);
    }
    headingSpyRef.current = observer;
    return () => observer.disconnect();
  }, [headings, docPath, lang]);

  const scrollToHeading = (anchor: string) => {
    articleRef.current?.querySelector(`#${CSS.escape(anchor)}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    setActiveAnchor(anchor);
  };

  return (
    <div className="docs-shell min-h-screen flex flex-col bg-[var(--bg)]">
      <header className="topbar">
        <div className="brand">
          <img src="/logo.svg" alt={productName} className="brand-logo-img" />
          <div className="brand-text">
            <span className="brand-title">{t('brand.title')}</span>
            <span className="brand-sub">Manager</span>
          </div>
        </div>
        <div className="flex items-center gap-3">
          <LanguageSwitcher />
          <button type="button" className="btn sm" onClick={() => navigate('/manager')}>
            {t('docs.backToConsole')}
          </button>
        </div>
      </header>

      <main className="flex-1 w-full max-w-[1760px] mx-auto px-6 py-8 flex gap-6 items-start">
        <div className="flex-1 flex gap-6 items-start min-h-0">
          <nav className="docs-toc-nav w-64 shrink-0 sticky top-[calc(var(--shell-topbar-height)_+_1.5rem)] flex flex-col max-h-[calc(100vh_-_var(--shell-topbar-height)_-_3rem)]">
            <div className="docs-toc-nav__header flex items-baseline gap-2 flex-wrap mb-2 px-1">
              <h1 className="text-base font-bold leading-snug text-[var(--text-strong)] m-0">
                {t('docs.title', { productName })}
              </h1>
            </div>
            <div className="docs-toc-tree">
              <TocTree
                nodes={toc}
                depth={0}
                activePath={docPath}
                onSelect={openDoc}
                expanded={expanded}
                onToggle={toggleExpanded}
              />
            </div>
          </nav>

          <article ref={articleRef} className="docs-body docs-article flex-1 min-w-0 card p-8 lg:p-10">
            {markdown != null ? (
              <MarkdownView
                key={`${lang}:${docPath}`}
                source={markdown}
                lang={lang}
                docPath={docPath}
                onHeadings={handleHeadings}
                onInternalDoc={(rel) => {
                  const resolved = resolveInternalDocPath(docPath, rel);
                  if (leaves.some((d) => d.path === resolved)) openDoc(resolved);
                }}
              />
            ) : (
              <p className="text-[var(--muted)]">{lang === 'zh' ? '未找到文档内容。' : 'Document not found.'}</p>
            )}
          </article>

          <aside className="docs-page-toc hidden xl:flex flex-col shrink-0 sticky top-[calc(var(--shell-topbar-height)_+_1.5rem)] max-h-[calc(100vh_-_var(--shell-topbar-height)_-_3rem)]">
            {headings.length > 0 && (
              <div className="docs-page-toc__header">
                <span className="docs-page-toc__title">{t('docs.onThisPage')}</span>
              </div>
            )}
            <nav className="docs-page-toc__nav">
              <div className="docs-headings">
                <PageHeadingTree
                  nodes={headingTree}
                  activeAnchor={activeAnchor}
                  expanded={headingExpanded}
                  onToggle={toggleHeadingExpanded}
                  onSelect={scrollToHeading}
                />
              </div>
            </nav>
          </aside>
        </div>
      </main>
    </div>
  );
}

function resolveInternalDocPath(fromDoc: string, rel: string): string {
  const cleaned = rel.replace(/\\/g, '/').replace(/^\.\//, '');
  if (!cleaned.includes('/')) {
    const dir = fromDoc.includes('/') ? fromDoc.slice(0, fromDoc.lastIndexOf('/')) : '';
    return dir ? `${dir}/${cleaned}` : cleaned;
  }
  const dir = fromDoc.includes('/') ? fromDoc.slice(0, fromDoc.lastIndexOf('/')) : '';
  const parts = (dir ? dir.split('/') : []).concat(cleaned.split('/'));
  const out: string[] = [];
  for (const part of parts) {
    if (!part || part === '.') continue;
    if (part === '..') {
      out.pop();
      continue;
    }
    out.push(part);
  }
  return out.join('/');
}
