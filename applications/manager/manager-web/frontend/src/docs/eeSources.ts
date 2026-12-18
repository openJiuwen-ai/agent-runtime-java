/**
 * 企业版文档源：agent-runtime/docs/jiuwenswarm-ee/{zh,en}
 * 通过 Vite ?raw / ?url 在构建期打进产物；目录与 SUMMARY.md 对齐。
 */

export type DocsLang = 'zh' | 'en';

export type DocsTocNode =
  | { type: 'group'; title: string; children: DocsTocNode[] }
  | { type: 'doc'; title: string; path: string };

// 相对本文件：src/docs → agent-runtime/docs/jiuwenswarm-ee
const DOC_ROOT = '../../../../../docs/jiuwenswarm-ee';

const mdModules = import.meta.glob<string>(
  '../../../../../docs/jiuwenswarm-ee/{zh,en}/**/*.md',
  { eager: true, query: '?raw', import: 'default' },
);

const imageModules = import.meta.glob<string>(
  '../../../../../docs/jiuwenswarm-ee/{zh,en}/**/*.{png,jpg,jpeg,gif,webp,svg}',
  { eager: true, query: '?url', import: 'default' },
);

function normalizeKey(key: string): string {
  return key.replace(/\\/g, '/');
}

/** decodeURIComponent 对裸 `%`（如 `100%.png`）会抛 URIError；失败时回退原文。 */
function safeDecodeURIComponent(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

function langPrefix(lang: DocsLang): string {
  return `${DOC_ROOT}/${lang}/`;
}

function toDocPath(moduleKey: string, lang: DocsLang): string | null {
  const key = normalizeKey(moduleKey);
  const prefix = langPrefix(lang);
  const idx = key.indexOf(prefix);
  if (idx < 0) return null;
  return safeDecodeURIComponent(key.slice(idx + prefix.length));
}

const mdByLang: Record<DocsLang, Map<string, string>> = { zh: new Map(), en: new Map() };
for (const [key, content] of Object.entries(mdModules)) {
  for (const lang of ['zh', 'en'] as DocsLang[]) {
    const path = toDocPath(key, lang);
    if (path) mdByLang[lang].set(path, content.replace(/^\uFEFF/, ''));
  }
}

const imageByResolved: Map<string, string> = new Map();
for (const [key, url] of Object.entries(imageModules)) {
  imageByResolved.set(normalizeKey(key), url);
  // 同时登记 decode 后的路径，兼容 %20 与空格两种写法
  const decodedKey = safeDecodeURIComponent(normalizeKey(key));
  if (decodedKey !== normalizeKey(key)) imageByResolved.set(decodedKey, url);
}

export function resolveDocsLang(language: string | undefined): DocsLang {
  return (language || 'zh').toLowerCase().startsWith('zh') ? 'zh' : 'en';
}

export function getDocsEntryPath(language?: string): string {
  return `/docs?lang=${resolveDocsLang(language)}`;
}

function parseSummary(summary: string): DocsTocNode[] {
  type Frame = { indent: number; children: DocsTocNode[] };
  const root: DocsTocNode[] = [];
  const stack: Frame[] = [{ indent: -1, children: root }];

  const lines = summary.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').split('\n');
  for (const raw of lines) {
    if (!raw.trim() || raw.trimStart().startsWith('#')) continue;
    const match = raw.match(/^(\s*)-\s+(.*)$/);
    if (!match) continue;
    const indent = match[1].length;
    const body = match[2].trim();
    const link = body.match(/^\[([^\]]+)\]\(([^)]+)\)$/);

    while (stack.length > 1 && indent <= stack[stack.length - 1].indent) {
      stack.pop();
    }
    const parent = stack[stack.length - 1].children;

    if (link) {
      const title = link[1].trim();
      const path = safeDecodeURIComponent(link[2].trim().replace(/^\.\//, ''));
      parent.push({ type: 'doc', title, path });
    } else {
      const group: DocsTocNode = { type: 'group', title: body, children: [] };
      parent.push(group);
      stack.push({ indent, children: group.children });
    }
  }
  return root;
}

export function getDocsToc(lang: DocsLang): DocsTocNode[] {
  const summary = mdByLang[lang].get('SUMMARY.md');
  if (!summary) return [];
  return parseSummary(summary);
}

export function listDocLeaves(nodes: DocsTocNode[]): Array<{ title: string; path: string }> {
  const out: Array<{ title: string; path: string }> = [];
  const walk = (list: DocsTocNode[]) => {
    for (const node of list) {
      if (node.type === 'doc') out.push({ title: node.title, path: node.path });
      else walk(node.children);
    }
  };
  walk(nodes);
  return out;
}

export function getDocMarkdown(lang: DocsLang, docPath: string): string | null {
  const normalized = safeDecodeURIComponent(docPath.replace(/^\.\//, ''));
  return mdByLang[lang].get(normalized) ?? null;
}

/** 将 md 内相对图片路径解析为构建产物 URL；解析不到返回 null，不抛异常。 */
export function resolveDocImage(lang: DocsLang, docPath: string, src: string): string | null {
  const cleaned = src.trim().replace(/\\/g, '/');
  if (/^(https?:|data:|blob:)/i.test(cleaned)) return cleaned;

  const docDir = docPath.includes('/') ? docPath.slice(0, docPath.lastIndexOf('/')) : '';
  const decoded = safeDecodeURIComponent(cleaned);
  // 相对 md 文件解析；允许 .. 跳出当前语言目录（英文文档引用 zh/assets）
  const normalized = normalizePosix(joinPosix(`${lang}/${docDir}`, decoded));
  const absolute = normalizePosix(`${DOC_ROOT}/${normalized}`);

  const hit =
    imageByResolved.get(absolute) ||
    imageByResolved.get(encodePathKeepSlash(absolute));
  if (hit) return hit;

  // 兜底：按文件名唯一匹配
  const base = decoded.split('/').pop();
  if (!base) return null;
  const hits: string[] = [];
  for (const [key, url] of imageByResolved) {
    if (key.endsWith(`/${base}`)) hits.push(url);
  }
  return hits.length === 1 ? hits[0] : null;
}

function joinPosix(baseDir: string, rel: string): string {
  if (rel.startsWith('/')) return rel.slice(1);
  const parts = (baseDir ? baseDir.split('/') : []).concat(rel.split('/'));
  return parts.filter((p) => p && p !== '.').join('/');
}

function normalizePosix(path: string): string {
  const parts: string[] = [];
  for (const part of path.split('/')) {
    if (!part || part === '.') continue;
    if (part === '..') {
      if (parts.length && parts[parts.length - 1] !== '..') parts.pop();
      else parts.push('..');
      continue;
    }
    parts.push(part);
  }
  return parts.join('/');
}

function encodePathKeepSlash(path: string): string {
  return path
    .split('/')
    .map((seg) => encodeURIComponent(seg))
    .join('/');
}
