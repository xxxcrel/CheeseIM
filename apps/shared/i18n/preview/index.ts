import enUS from './en-US.json';
import zhCN from './zh-CN.json';
import { normalizeAppLocale, type AppLocale } from '../errors';

export type PreviewDict = Record<string, string>;

const PREVIEW_DICTS: Record<AppLocale, PreviewDict> = {
  'en-US': enUS,
  'zh-CN': zhCN,
};

export interface PreviewRenderOptions {
  previewType?: string | null;
  isSelf?: boolean;
  locale?: string | null;
  fallbackText?: string | null;
}

/**
 * 按结构化 MessagePreviewType 渲染多语言预览文案；
 * 对于 FILE 类型，若服务端已带文件名（如 "[File] report.pdf"），保留文件名并仅本地化前缀。
 */
export function resolvePreviewText(options: PreviewRenderOptions): string {
  const locale = normalizeAppLocale(options.locale);
  const dict = PREVIEW_DICTS[locale] ?? PREVIEW_DICTS['en-US'];
  const rawType = options.previewType?.trim().toUpperCase();
  const fallback = options.fallbackText?.trim() ?? '';

  if (!rawType || rawType === 'TEXT') {
    return fallback;
  }

  if (rawType === 'REVOKE') {
    const key = options.isSelf ? 'REVOKE_SELF' : 'REVOKE_PEER';
    return dict[key] ?? PREVIEW_DICTS['en-US'][key] ?? fallback;
  }

  if (rawType === 'FILE') {
    const fileLabel = dict.FILE ?? PREVIEW_DICTS['en-US'].FILE ?? '[File]';
    const match = fallback.match(/^(?:\[File\]|\[文件\])\s+(.+)$/);
    if (match && match[1]) {
      return `${fileLabel} ${match[1]}`;
    }
    return fileLabel;
  }

  return dict[rawType] ?? PREVIEW_DICTS['en-US'][rawType] ?? fallback;
}
