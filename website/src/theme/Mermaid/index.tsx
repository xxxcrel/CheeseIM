import React, {
  type ReactNode,
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
} from 'react';
import { createPortal } from 'react-dom';
import ErrorBoundary from '@docusaurus/ErrorBoundary';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
import { ErrorBoundaryErrorMessageFallback } from '@docusaurus/theme-common';
import {
  MermaidContainerClassName,
  useMermaidRenderResult,
} from '@docusaurus/theme-mermaid/client';
import type { RenderResult } from 'mermaid';
import type { Props } from '@theme/Mermaid';
import styles from './styles.module.css';

const MIN_INLINE_READABLE_SCALE = 0.72;
const WIDE_DIAGRAM_DEFAULT_SCALE = 0.86;
const MIN_ZOOM = 0.35;
const MAX_ZOOM = 3;
const ZOOM_STEP = 0.15;

interface SvgSize {
  width: number;
  height: number;
}

function parseSvgSize(svgMarkup: string): SvgSize | null {
  const viewBoxMatch = svgMarkup.match(
    /viewBox=["']\s*([-\d.]+)\s+([-\d.]+)\s+([\d.]+)\s+([\d.]+)\s*["']/i,
  );
  if (viewBoxMatch) {
    const width = Number.parseFloat(viewBoxMatch[3]);
    const height = Number.parseFloat(viewBoxMatch[4]);
    if (Number.isFinite(width) && Number.isFinite(height) && width > 0 && height > 0) {
      return { width, height };
    }
  }
  const widthMatch = svgMarkup.match(/\bwidth=["']([\d.]+)(?:px)?["']/i);
  const heightMatch = svgMarkup.match(/\bheight=["']([\d.]+)(?:px)?["']/i);
  if (widthMatch && heightMatch) {
    const width = Number.parseFloat(widthMatch[1]);
    const height = Number.parseFloat(heightMatch[1]);
    if (Number.isFinite(width) && Number.isFinite(height) && width > 0 && height > 0) {
      return { width, height };
    }
  }
  return null;
}

/**
 * 为全屏副本重写 SVG 内部 id 与引用，避免与正文内联 SVG 的 defs/marker 发生 ID 冲突导致箭头消失。
 */
function scopeSvgIds(svgMarkup: string, prefix: string): string {
  const ids = new Set<string>();
  const idRegex = /\bid=["']([^"']+)["']/g;
  let match: RegExpExecArray | null;
  while ((match = idRegex.exec(svgMarkup)) !== null) {
    ids.add(match[1]);
  }
  if (ids.size === 0) {
    return svgMarkup;
  }
  let scoped = svgMarkup;
  for (const id of ids) {
    const escaped = id.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const nextId = `${prefix}${id}`;
    scoped = scoped
      .replace(new RegExp(`\\bid=(["'])${escaped}\\1`, 'g'), `id=$1${nextId}$1`)
      .replace(new RegExp(`url\\(#${escaped}\\)`, 'g'), `url(#${nextId})`)
      .replace(new RegExp(`(xlink:)?href=(["'])#${escaped}\\2`, 'g'), `$1href=$2#${nextId}$2`)
      .replace(new RegExp(`#${escaped}(?=[\\s,{:.\\[])`, 'g'), `#${nextId}`);
  }
  return scoped;
}

function clampZoom(value: number): number {
  return Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, Math.round(value * 100) / 100));
}

function applySvgDimensions(container: HTMLDivElement | null, size: SvgSize | null, scale: number) {
  if (!container) {
    return;
  }
  const svg = container.querySelector('svg');
  if (!svg) {
    return;
  }
  svg.style.maxWidth = 'none';
  svg.style.height = 'auto';
  if (size) {
    svg.style.width = `${Math.round(size.width * scale)}px`;
  }
}

interface Labels {
  zoomOut: string;
  zoomIn: string;
  fit: string;
  actualSize: string;
  fullscreen: string;
  close: string;
  dragHint: string;
  modalHint: string;
}

function useLabels(): Labels {
  const { i18n } = useDocusaurusContext();
  const isEn = i18n.currentLocale === 'en';
  return isEn
    ? {
        zoomOut: 'Zoom out',
        zoomIn: 'Zoom in',
        fit: 'Fit',
        actualSize: '1:1',
        fullscreen: 'Fullscreen',
        close: 'Close (Esc)',
        dragHint: 'Drag to scroll · Double-click for fullscreen',
        modalHint: 'Scroll to zoom · Drag to pan · Esc to close',
      }
    : {
        zoomOut: '缩小',
        zoomIn: '放大',
        fit: '适应宽度',
        actualSize: '1:1',
        fullscreen: '全屏查看',
        close: '关闭 (Esc)',
        dragHint: '可左右拖动 · 双击全屏查看',
        modalHint: '滚轮缩放 · 拖动画布 · Esc 关闭',
      };
}

function MermaidModal({
  svgMarkup,
  svgSize,
  labels,
  onClose,
}: {
  svgMarkup: string;
  svgSize: SvgSize | null;
  labels: Labels;
  onClose: () => void;
}): ReactNode {
  const uid = useId().replace(/[^a-zA-Z0-9_-]/g, '');
  const scopedSvg = useMemo(() => scopeSvgIds(svgMarkup, `m-${uid}-`), [svgMarkup, uid]);

  const stageRef = useRef<HTMLDivElement | null>(null);
  const svgHostRef = useRef<HTMLDivElement | null>(null);

  const [scale, setScale] = useState(1);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const [dragging, setDragging] = useState(false);
  const dragOriginRef = useRef<{ x: number; y: number; ox: number; oy: number } | null>(null);

  const computeFitScale = useCallback(() => {
    const stage = stageRef.current;
    if (!stage || !svgSize) {
      return 1;
    }
    const padding = 56;
    const availW = Math.max(240, stage.clientWidth - padding);
    const availH = Math.max(200, stage.clientHeight - padding);
    const ratio = Math.min(availW / svgSize.width, availH / svgSize.height, 1.35);
    return clampZoom(ratio);
  }, [svgSize]);

  useEffect(() => {
    setScale(computeFitScale());
    setOffset({ x: 0, y: 0 });
  }, [computeFitScale]);

  useEffect(() => {
    applySvgDimensions(svgHostRef.current, svgSize, scale);
  }, [scopedSvg, svgSize, scale]);

  useEffect(() => {
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        onClose();
      } else if (event.key === '+' || event.key === '=') {
        setScale((s) => clampZoom(s + ZOOM_STEP));
      } else if (event.key === '-') {
        setScale((s) => clampZoom(s - ZOOM_STEP));
      } else if (event.key === '0') {
        setScale(computeFitScale());
        setOffset({ x: 0, y: 0 });
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      document.body.style.overflow = prevOverflow;
      window.removeEventListener('keydown', onKeyDown);
    };
  }, [onClose, computeFitScale]);

  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) {
      return;
    }
    const onWheel = (event: WheelEvent) => {
      event.preventDefault();
      const delta = event.deltaY < 0 ? ZOOM_STEP : -ZOOM_STEP;
      setScale((s) => clampZoom(s + delta));
    };
    stage.addEventListener('wheel', onWheel, { passive: false });
    return () => stage.removeEventListener('wheel', onWheel);
  }, []);

  const handlePointerDown = (event: React.PointerEvent<HTMLDivElement>) => {
    if (event.button !== 0) {
      return;
    }
    event.currentTarget.setPointerCapture(event.pointerId);
    setDragging(true);
    dragOriginRef.current = {
      x: event.clientX,
      y: event.clientY,
      ox: offset.x,
      oy: offset.y,
    };
  };

  const handlePointerMove = (event: React.PointerEvent<HTMLDivElement>) => {
    const origin = dragOriginRef.current;
    if (!origin) {
      return;
    }
    setOffset({
      x: origin.ox + (event.clientX - origin.x),
      y: origin.oy + (event.clientY - origin.y),
    });
  };

  const handlePointerUp = (event: React.PointerEvent<HTMLDivElement>) => {
    if (dragOriginRef.current) {
      dragOriginRef.current = null;
      setDragging(false);
      if (event.currentTarget.hasPointerCapture(event.pointerId)) {
        event.currentTarget.releasePointerCapture(event.pointerId);
      }
    }
  };

  const handleDoubleClick = () => {
    const fit = computeFitScale();
    if (Math.abs(scale - fit) < 0.08) {
      setScale(clampZoom(Math.max(1.2, fit * 1.45)));
    } else {
      setScale(fit);
      setOffset({ x: 0, y: 0 });
    }
  };

  return createPortal(
    <div
      className={styles.modalBackdrop}
      role="dialog"
      aria-modal="true"
      onClick={(event) => {
        if (event.target === event.currentTarget) {
          onClose();
        }
      }}>
      <div className={styles.modalDialog}>
        <div className={styles.modalToolbar}>
          <span className={styles.hintText}>{labels.modalHint}</span>
          <div className={styles.toolbarGroup}>
            <button
              type="button"
              className={styles.toolBtn}
              title={labels.zoomOut}
              onClick={() => setScale((s) => clampZoom(s - ZOOM_STEP))}>
              −
            </button>
            <span className={styles.zoomBadge}>{Math.round(scale * 100)}%</span>
            <button
              type="button"
              className={styles.toolBtn}
              title={labels.zoomIn}
              onClick={() => setScale((s) => clampZoom(s + ZOOM_STEP))}>
              +
            </button>
            <button
              type="button"
              className={styles.toolBtn}
              onClick={() => {
                setScale(computeFitScale());
                setOffset({ x: 0, y: 0 });
              }}>
              {labels.fit}
            </button>
            <button
              type="button"
              className={styles.toolBtn}
              onClick={() => {
                setScale(1);
                setOffset({ x: 0, y: 0 });
              }}>
              {labels.actualSize}
            </button>
            <button
              type="button"
              className={`${styles.toolBtn} ${styles.closeBtn}`}
              title={labels.close}
              onClick={onClose}>
              ✕
            </button>
          </div>
        </div>
        <div
          ref={stageRef}
          className={`${styles.modalStage} ${dragging ? styles.dragging : ''}`}
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={handlePointerUp}
          onPointerCancel={handlePointerUp}
          onDoubleClick={handleDoubleClick}>
          <div
            ref={svgHostRef}
            className={`${MermaidContainerClassName} ${styles.modalSvgHost}`}
            style={{ transform: `translate3d(${offset.x}px, ${offset.y}px, 0)` }}
            // eslint-disable-next-line react/no-danger
            dangerouslySetInnerHTML={{ __html: scopedSvg }}
          />
        </div>
      </div>
    </div>,
    document.body,
  );
}

function MermaidRenderResult({ renderResult }: { renderResult: RenderResult }): ReactNode {
  const labels = useLabels();
  const viewportRef = useRef<HTMLDivElement | null>(null);
  const svgHostRef = useRef<HTMLDivElement | null>(null);

  const svgSize = useMemo(() => parseSvgSize(renderResult.svg), [renderResult.svg]);

  const [containerWidth, setContainerWidth] = useState(0);
  const [manualScale, setManualScale] = useState<number | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [dragging, setDragging] = useState(false);
  const dragStateRef = useRef<{ startX: number; scrollLeft: number } | null>(null);

  useEffect(() => {
    setManualScale(null);
  }, [renderResult.svg]);

  useEffect(() => {
    const host = svgHostRef.current;
    if (host) {
      renderResult.bindFunctions?.(host);
    }
  }, [renderResult]);

  useEffect(() => {
    const viewport = viewportRef.current;
    if (!viewport) {
      return;
    }
    const updateWidth = () => {
      setContainerWidth(Math.max(0, viewport.clientWidth - 32));
    };
    updateWidth();
    if (typeof ResizeObserver === 'undefined') {
      return;
    }
    const observer = new ResizeObserver(updateWidth);
    observer.observe(viewport);
    return () => observer.disconnect();
  }, []);

  const fitScale = useMemo(() => {
    if (!svgSize || containerWidth <= 0) {
      return 1;
    }
    return clampZoom(Math.min(1, containerWidth / svgSize.width));
  }, [svgSize, containerWidth]);

  // 宽图（如多参与者时序图）若强行压缩至适应宽度会导致字体过小，默认保持可读比例并支持横向拖动与一键全屏。
  const autoScale = useMemo(() => {
    if (!svgSize || containerWidth <= 0) {
      return 1;
    }
    if (fitScale < MIN_INLINE_READABLE_SCALE) {
      return WIDE_DIAGRAM_DEFAULT_SCALE;
    }
    return fitScale;
  }, [svgSize, containerWidth, fitScale]);

  const effectiveScale = manualScale ?? autoScale;
  const isOverflowing = Boolean(
    svgSize && containerWidth > 0 && svgSize.width * effectiveScale > containerWidth + 4,
  );

  useEffect(() => {
    applySvgDimensions(svgHostRef.current, svgSize, effectiveScale);
  }, [renderResult.svg, svgSize, effectiveScale]);

  const handlePointerDown = (event: React.PointerEvent<HTMLDivElement>) => {
    if (!isOverflowing || event.button !== 0) {
      return;
    }
    const viewport = viewportRef.current;
    if (!viewport) {
      return;
    }
    viewport.setPointerCapture(event.pointerId);
    setDragging(true);
    dragStateRef.current = {
      startX: event.clientX,
      scrollLeft: viewport.scrollLeft,
    };
  };

  const handlePointerMove = (event: React.PointerEvent<HTMLDivElement>) => {
    const state = dragStateRef.current;
    const viewport = viewportRef.current;
    if (!state || !viewport) {
      return;
    }
    viewport.scrollLeft = state.scrollLeft - (event.clientX - state.startX);
  };

  const handlePointerUp = (event: React.PointerEvent<HTMLDivElement>) => {
    const viewport = viewportRef.current;
    if (dragStateRef.current) {
      dragStateRef.current = null;
      setDragging(false);
      if (viewport && viewport.hasPointerCapture(event.pointerId)) {
        viewport.releasePointerCapture(event.pointerId);
      }
    }
  };

  return (
    <>
      <div className={styles.mermaidCard}>
        <div className={styles.toolbar}>
          <span className={styles.hintText}>
            {isOverflowing ? labels.dragHint : ''}
          </span>
          <div className={styles.toolbarGroup}>
            <button
              type="button"
              className={styles.toolBtn}
              title={labels.zoomOut}
              onClick={() => setManualScale(clampZoom(effectiveScale - ZOOM_STEP))}>
              −
            </button>
            <span className={styles.zoomBadge}>{Math.round(effectiveScale * 100)}%</span>
            <button
              type="button"
              className={styles.toolBtn}
              title={labels.zoomIn}
              onClick={() => setManualScale(clampZoom(effectiveScale + ZOOM_STEP))}>
              +
            </button>
            <button
              type="button"
              className={`${styles.toolBtn} ${
                Math.abs(effectiveScale - fitScale) < 0.02 ? styles.toolBtnActive : ''
              }`}
              onClick={() => setManualScale(fitScale)}>
              {labels.fit}
            </button>
            <button
              type="button"
              className={`${styles.toolBtn} ${
                Math.abs(effectiveScale - 1) < 0.02 ? styles.toolBtnActive : ''
              }`}
              onClick={() => setManualScale(1)}>
              {labels.actualSize}
            </button>
            <button
              type="button"
              className={`${styles.toolBtn} ${styles.fullscreenBtn}`}
              title={labels.fullscreen}
              onClick={() => setModalOpen(true)}>
              ⤢ {labels.fullscreen}
            </button>
          </div>
        </div>
        <div
          ref={viewportRef}
          className={`${styles.viewport} ${isOverflowing ? styles.scrollable : ''} ${
            dragging ? styles.dragging : ''
          }`}
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={handlePointerUp}
          onPointerCancel={handlePointerUp}
          onDoubleClick={() => setModalOpen(true)}>
          <div
            ref={svgHostRef}
            className={`${MermaidContainerClassName} ${styles.svgHost}`}
            // eslint-disable-next-line react/no-danger
            dangerouslySetInnerHTML={{ __html: renderResult.svg }}
          />
        </div>
      </div>
      {modalOpen && (
        <MermaidModal
          svgMarkup={renderResult.svg}
          svgSize={svgSize}
          labels={labels}
          onClose={() => setModalOpen(false)}
        />
      )}
    </>
  );
}

function MermaidRenderer({ value }: Props): ReactNode {
  const renderResult = useMermaidRenderResult({ text: value });
  if (renderResult === null) {
    return null;
  }
  return <MermaidRenderResult renderResult={renderResult} />;
}

/**
 * 增强版 Mermaid 渲染容器：宽图保持可读比例并支持内联缩放、横向拖拽与全屏无损缩放查看。
 */
export default function Mermaid(props: Props): ReactNode {
  return (
    <ErrorBoundary
      fallback={(params) => <ErrorBoundaryErrorMessageFallback {...params} />}>
      <MermaidRenderer {...props} />
    </ErrorBoundary>
  );
}
