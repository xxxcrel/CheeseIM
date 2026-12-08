import { useEffect, useRef } from "react";
import type { WallpaperMode } from "../types/im";
import { getWallpaperPreset } from "../utils/wallpapers";

interface StageBackdropProps {
  wallpaper: WallpaperMode;
  effectiveTheme: "light" | "dark";
}

/**
 * QuotaView 灵感顶部柔和光学光束 Canvas（支持切后台暂停与 prefers-reduced-motion 自动静态渲染）。
 */
function TopBeamCanvas({ effectiveTheme }: { effectiveTheme: "light" | "dark" }) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    const reduceMotion = window.matchMedia?.("(prefers-reduced-motion: reduce)").matches ?? false;
    let rafId = 0;
    let width = 0;
    let height = 0;

    const resize = () => {
      const dpr = Math.min(window.devicePixelRatio || 1, 1.5);
      width = window.innerWidth;
      height = window.innerHeight;
      canvas.width = Math.floor(width * dpr);
      canvas.height = Math.floor(height * dpr);
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    };

    resize();
    window.addEventListener("resize", resize);

    const drawFrame = (tSec: number) => {
      ctx.clearRect(0, 0, width, height);

      const isDark = effectiveTheme === "dark";
      const cx = width * (0.5 + Math.sin(tSec * 0.22) * 0.045);
      const beamRadius = Math.max(width * 0.62, 680);

      // 主顶光束（柔和冷白/冰蓝光晕）
      const mainGrad = ctx.createRadialGradient(cx, -height * 0.08, 20, cx, height * 0.08, beamRadius);
      if (isDark) {
        mainGrad.addColorStop(0, "rgba(186, 214, 255, 0.24)");
        mainGrad.addColorStop(0.32, "rgba(96, 165, 250, 0.11)");
        mainGrad.addColorStop(0.68, "rgba(30, 58, 138, 0.04)");
        mainGrad.addColorStop(1, "rgba(5, 6, 8, 0)");
      } else {
        mainGrad.addColorStop(0, "rgba(59, 130, 246, 0.22)");
        mainGrad.addColorStop(0.36, "rgba(148, 163, 184, 0.14)");
        mainGrad.addColorStop(0.72, "rgba(226, 232, 240, 0.05)");
        mainGrad.addColorStop(1, "rgba(241, 245, 249, 0)");
      }
      ctx.fillStyle = mainGrad;
      ctx.fillRect(0, 0, width, height);

      // 侧翼柔光带（极慢漂移）
      const sideX = width * (0.52 + Math.cos(tSec * 0.17) * 0.14);
      const sideY = height * (0.14 + Math.sin(tSec * 0.13) * 0.04);
      const sideGrad = ctx.createRadialGradient(sideX, sideY, 10, sideX, sideY, width * 0.36);
      if (isDark) {
        sideGrad.addColorStop(0, "rgba(147, 197, 253, 0.13)");
        sideGrad.addColorStop(0.5, "rgba(56, 189, 248, 0.05)");
        sideGrad.addColorStop(1, "rgba(5, 6, 8, 0)");
      } else {
        sideGrad.addColorStop(0, "rgba(96, 165, 250, 0.14)");
        sideGrad.addColorStop(0.55, "rgba(186, 230, 253, 0.06)");
        sideGrad.addColorStop(1, "rgba(241, 245, 249, 0)");
      }
      ctx.fillStyle = sideGrad;
      ctx.fillRect(0, 0, width, height);
    };

    if (reduceMotion) {
      drawFrame(0);
    } else {
      const start = performance.now();
      const loop = (now: number) => {
        if (!document.hidden) {
          drawFrame((now - start) / 1000);
        }
        rafId = window.requestAnimationFrame(loop);
      };
      rafId = window.requestAnimationFrame(loop);
    }

    return () => {
      window.removeEventListener("resize", resize);
      if (rafId) window.cancelAnimationFrame(rafId);
    };
  }, [effectiveTheme]);

  return <canvas ref={canvasRef} className="stage-beam-canvas" aria-hidden="true" />;
}

export function StageBackdrop({ wallpaper, effectiveTheme }: StageBackdropProps) {
  const preset = getWallpaperPreset(wallpaper);

  return (
    <div className="stage-backdrop" aria-hidden="true">
      {preset.category === "photo" && preset.imageUrl && (
        <>
          <div
            className="stage-photo-layer"
            style={{ backgroundImage: `url("${preset.imageUrl}")` }}
          />
          <div
            className="stage-scrim-layer"
            style={{
              background:
                effectiveTheme === "dark"
                  ? "rgba(5, 6, 10, 0.56)"
                  : preset.isDarkSurface
                    ? "rgba(244, 246, 250, 0.14)"
                    : "rgba(240, 244, 248, 0.16)",
            }}
          />
        </>
      )}

      {preset.category === "solid" && (
        <div className="stage-solid-layer" style={{ backgroundColor: preset.solidColor }} />
      )}

      {preset.id === "dyn-beam" && (
        <div
          className="stage-dyn-layer"
          style={{
            background:
              effectiveTheme === "dark"
                ? "linear-gradient(180deg, #080a10 0%, #050608 100%)"
                : "linear-gradient(180deg, #e7edf5 0%, #edf1f7 100%)",
          }}
        >
          <TopBeamCanvas effectiveTheme={effectiveTheme} />
        </div>
      )}

      {preset.id === "dyn-aurora" && (
        <div
          className={`stage-dyn-layer stage-aurora ${
            effectiveTheme === "dark" ? "stage-aurora--dark" : "stage-aurora--light"
          }`}
        >
          <div className="stage-aurora__orb stage-aurora__orb--1" />
          <div className="stage-aurora__orb stage-aurora__orb--2" />
          <div className="stage-aurora__orb stage-aurora__orb--3" />
        </div>
      )}

      {preset.id === "dyn-grid" && (
        <div
          className={`stage-dyn-layer stage-grid ${
            effectiveTheme === "dark" ? "stage-grid--dark" : "stage-grid--light"
          }`}
        >
          <div className="stage-grid__glow" />
          <div className="stage-grid__dots" />
        </div>
      )}

      {/* 极细微光学胶片颗粒质感层（借鉴 QuotaView optical-grain） */}
      <div className="stage-optical-grain" />
    </div>
  );
}
