import { Ban, Check, Sparkles } from "lucide-react";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import { WALLPAPER_PRESETS, type WallpaperCategory } from "../utils/wallpapers";

/**
 * 共享背景壁纸选择器：Web 端控制舞台背景，桌面端控制登录页与聊天画布背景。
 */
export function WallpaperSettingsSection() {
  const platform = useIMPlatform();
  const wallpaper = useIMStore((s) => s.preferences.wallpaper || "mist");
  const updatePreferences = useIMStore((s) => s.updatePreferences);

  const allowNone = platform.variant === "desktop";

  return (
    <section
      className="rounded-[12px] p-5 flex flex-col gap-4"
      style={{
        background: "var(--bg-canvas)",
        border: "1px solid var(--border-hairline)",
        boxShadow: "var(--shadow-subtle)",
      }}
    >
      <div className="flex items-center justify-between gap-2">
        <span className="text-[13.5px] font-semibold">
          {platform.variant === "desktop" ? "聊天与登录背景" : "舞台背景"}
        </span>
        {allowNone && (
          <button
            type="button"
            onClick={() => void updatePreferences({ wallpaper: "none" })}
            className="inline-flex items-center gap-1 text-xs font-medium px-2.5 py-1 rounded-[7px] cursor-pointer transition-colors"
            style={{
              background: wallpaper === "none" ? "var(--accent-soft)" : "var(--bg-surface)",
              color: wallpaper === "none" ? "var(--accent)" : "var(--ink-secondary)",
              border: `1px solid ${wallpaper === "none" ? "var(--accent)" : "var(--border-hairline)"}`,
            }}
          >
            <Ban size={12} />
            纯净无壁纸
          </button>
        )}
      </div>

      {(
        [
          { cat: "photo", title: "精选静谧壁纸" },
          { cat: "dynamic", title: "动态光学背景" },
          { cat: "solid", title: "精选纯色画布" },
        ] as Array<{ cat: WallpaperCategory; title: string }>
      ).map((group) => {
        const items = WALLPAPER_PRESETS.filter((p) => p.category === group.cat);
        return (
          <div key={group.cat} className="space-y-2">
            <div
              className="text-[11.5px] font-medium flex items-center gap-1"
              style={{ color: "var(--ink-tertiary)" }}
            >
              {group.cat === "dynamic" && <Sparkles size={11} />}
              {group.title}
            </div>
            <div
              className={
                group.cat === "solid"
                  ? "grid grid-cols-5 gap-2"
                  : group.cat === "dynamic"
                    ? "grid grid-cols-3 gap-2.5"
                    : "grid grid-cols-2 sm:grid-cols-4 gap-2.5"
              }
            >
              {items.map((preset) => {
                const active = wallpaper === preset.id;
                return (
                  <button
                    key={preset.id}
                    type="button"
                    onClick={() => void updatePreferences({ wallpaper: preset.id })}
                    className="group text-left rounded-[10px] p-1.5 cursor-pointer transition-all"
                    style={{
                      background: active ? "var(--accent-soft)" : "var(--bg-sidebar)",
                      border: `1.5px solid ${active ? "var(--accent)" : "var(--border-hairline)"}`,
                    }}
                  >
                    <div
                      className="relative w-full h-11 rounded-[7px] overflow-hidden mb-1.5"
                      style={{
                        background: preset.previewCss,
                        border: "1px solid rgba(128,128,128,0.18)",
                      }}
                    >
                      {active && (
                        <span
                          className="absolute top-1 right-1 w-4 h-4 rounded-full flex items-center justify-center"
                          style={{ background: "var(--accent)", color: "#ffffff" }}
                        >
                          <Check size={10} strokeWidth={3} />
                        </span>
                      )}
                    </div>
                    <div
                      className="text-[11.5px] font-medium truncate px-0.5"
                      style={{ color: "var(--ink-primary)" }}
                    >
                      {preset.label}
                    </div>
                    {group.cat !== "solid" && (
                      <div
                        className="text-[10.5px] truncate px-0.5"
                        style={{ color: "var(--ink-tertiary)" }}
                      >
                        {preset.subtitle}
                      </div>
                    )}
                  </button>
                );
              })}
            </div>
          </div>
        );
      })}
    </section>
  );
}
