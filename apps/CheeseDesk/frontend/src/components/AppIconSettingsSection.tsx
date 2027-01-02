import { useEffect, useMemo, useState } from "react";
import { Check, RotateCcw, Sparkles } from "lucide-react";
import { normalizeAppLocale, useIMStore } from "@cheeseim/ui";
import { deskAppIconUrl, deskListAppIcons, type DeskAppIconPreset } from "../services/deskApiBridge";

const DEFAULT_APP_ICON_ID = "obsidian";

/**
 * 与 Go 后端 internal/appicon 目录保持一致的初始预设表，避免设置页首次展开闪烁。
 */
const FALLBACK_APP_ICON_PRESETS: DeskAppIconPreset[] = [
  {
    id: "obsidian",
    name: "深钴炭黑",
    nameEn: "Carbon Obsidian",
    group: "classic",
    description: "经典炭黑渐变底色与暖金 C 标，百搭深浅桌面",
    descriptionEn: "Classic obsidian slate backdrop with sculpted gold C",
  },
  {
    id: "espresso",
    name: "深焙焦糖",
    nameEn: "Roasted Espresso",
    group: "classic",
    description: "深焙焦糖棕渐变与暖金微光自然呼应",
    descriptionEn: "Warm espresso gradient harmonizing with golden highlights",
  },
  {
    id: "cobalt",
    name: "皇家钴蓝",
    nameEn: "Royal Cobalt",
    group: "classic",
    description: "高对比度钴蓝底色，在深浅 Dock 均极具辨识度",
    descriptionEn: "High-contrast royal cobalt backdrop for crisp visibility",
  },
  {
    id: "teal",
    name: "深松翠墨",
    nameEn: "Deep Pine Teal",
    group: "classic",
    description: "沉稳松绿渐变底色，柔和耐看适合长时办公",
    descriptionEn: "Calm deep pine teal gradient balanced for daily focus",
  },
  {
    id: "liquid-glass",
    name: "液态玻璃",
    nameEn: "Liquid Glass",
    group: "style",
    description: "半透明琥珀水晶折射质感，与液态玻璃界面呼应",
    descriptionEn: "Translucent amber crystal glass crafted for Liquid Glass",
  },
  {
    id: "titanium",
    name: "钛金工艺",
    nameEn: "Brushed Titanium",
    group: "style",
    description: "CNC 拉丝香槟钛金与深空黑阳极氧化底板",
    descriptionEn: "CNC brushed champagne titanium over space-black aluminum",
  },
  {
    id: "neon",
    name: "暗夜流光",
    nameEn: "Midnight Neon",
    group: "style",
    description: "午夜紫底色叠加折角内侧珊瑚粉微光",
    descriptionEn: "Luminous amber ribbon with subtle coral inner-fold glow",
  },
  {
    id: "monochrome",
    name: "极简陶瓷",
    nameEn: "Porcelain Mono",
    group: "style",
    description: "哑光瓷白浮雕与炭黑底色，纯净单色风格",
    descriptionEn: "Matte porcelain white relief over minimal charcoal",
  },
];

/**
 * CheeseDesk 桌面端应用图标选择器：
 * 经 IMPlatformConfig.renderAppearanceExtra 挂载到「外观与背景」页，支持经典配色与材质风格实时切换。
 */
export function AppIconSettingsSection() {
  const preferences = useIMStore((s) => s.preferences);
  const updatePreferences = useIMStore((s) => s.updatePreferences);
  const showToast = useIMStore((s) => s.showToast);

  const [presets, setPresets] = useState<DeskAppIconPreset[]>(FALLBACK_APP_ICON_PRESETS);

  useEffect(() => {
    let alive = true;
    void deskListAppIcons()
      .then((list) => {
        if (alive && list.length > 0) {
          setPresets(list);
        }
      })
      .catch(() => {
        // 保持内置预设列表
      });
    return () => {
      alive = false;
    };
  }, []);

  const locale = normalizeAppLocale(preferences.locale);
  const isEn = locale === "en-US";
  const currentIconId = preferences.appIcon || DEFAULT_APP_ICON_ID;

  const isMac = useMemo(
    () =>
      typeof navigator !== "undefined" &&
      /mac/i.test(navigator.platform || navigator.userAgent),
    [],
  );

  const currentPreset = useMemo(
    () => presets.find((p) => p.id === currentIconId) ?? presets[0],
    [presets, currentIconId],
  );

  const groups = useMemo(
    () => [
      {
        key: "classic",
        title: isEn ? "Classic Colorways" : "经典配色",
        items: presets.filter((p) => p.group === "classic"),
      },
      {
        key: "style",
        title: isEn ? "Material & Craft Styles" : "材质风格",
        items: presets.filter((p) => p.group === "style"),
      },
    ],
    [presets, isEn],
  );

  const handleSelect = async (preset: DeskAppIconPreset) => {
    if (preset.id === currentIconId) return;
    await updatePreferences({ appIcon: preset.id });
    const label = isEn ? preset.nameEn : preset.name;
    showToast("info", isEn ? `App icon switched to ${label}` : `应用图标已切换为「${label}」`);
  };

  return (
    <section
      className="rounded-[12px] p-5 flex flex-col gap-4"
      style={{
        background: "var(--bg-canvas)",
        border: "1px solid var(--border-hairline)",
        boxShadow: "var(--shadow-subtle)",
      }}
    >
      <div className="flex items-center justify-between gap-3">
        <div>
          <div className="text-[13.5px] font-semibold" style={{ color: "var(--ink-primary)" }}>
            {isEn ? "App Icon" : "应用图标"}
          </div>
          <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
            {currentPreset
              ? isEn
                ? `Active: ${currentPreset.nameEn} · ${currentPreset.descriptionEn}`
                : `当前生效：${currentPreset.name} · ${currentPreset.description}`
              : ""}
          </div>
        </div>

        {currentIconId !== DEFAULT_APP_ICON_ID && (
          <button
            type="button"
            onClick={() => {
              const def = presets.find((p) => p.id === DEFAULT_APP_ICON_ID);
              if (def) void handleSelect(def);
            }}
            className="inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-[8px] text-[12px] font-medium cursor-pointer transition-colors shrink-0"
            style={{
              background: "var(--bg-sidebar)",
              color: "var(--ink-secondary)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            <RotateCcw size={12} />
            {isEn ? "Reset Default" : "恢复默认"}
          </button>
        )}
      </div>

      {groups.map((group) => (
        <div key={group.key} className="space-y-2.5">
          <div
            className="text-[11.5px] font-medium flex items-center gap-1"
            style={{ color: "var(--ink-tertiary)" }}
          >
            {group.key === "style" && <Sparkles size={11} />}
            {group.title}
          </div>

          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5">
            {group.items.map((preset) => {
              const active = preset.id === currentIconId;
              const label = isEn ? preset.nameEn : preset.name;
              const desc = isEn ? preset.descriptionEn : preset.description;

              return (
                <button
                  key={preset.id}
                  type="button"
                  aria-pressed={active}
                  title={desc}
                  onClick={() => void handleSelect(preset)}
                  className="group relative rounded-[11px] px-2.5 py-3 flex flex-col items-center gap-2 text-center cursor-pointer transition-all"
                  style={{
                    background: active ? "var(--selection-bg)" : "var(--bg-sidebar)",
                    border: `1.5px solid ${active ? "var(--selection-border)" : "var(--border-hairline)"}`,
                  }}
                >
                  {active && (
                    <span
                      className="absolute top-2 right-2 w-4 h-4 rounded-full flex items-center justify-center"
                      style={{
                        background: "var(--accent)",
                        color: "var(--ink-on-accent)",
                      }}
                    >
                      <Check size={10} strokeWidth={3} />
                    </span>
                  )}

                  <img
                    src={deskAppIconUrl(preset.id)}
                    alt={label}
                    width={56}
                    height={56}
                    draggable={false}
                    className="w-14 h-14 object-contain transition-transform duration-150 group-hover:scale-[1.05]"
                    style={{
                      filter: "drop-shadow(0 4px 10px rgba(0, 0, 0, 0.28))",
                    }}
                  />

                  <span
                    className="text-[12px] font-medium leading-tight truncate max-w-full"
                    style={{
                      color: active ? "var(--ink-primary)" : "var(--ink-secondary)",
                    }}
                  >
                    {label}
                  </span>
                </button>
              );
            })}
          </div>
        </div>
      ))}

      <div
        className="text-[11px] pt-2 leading-relaxed"
        style={{
          color: "var(--ink-tertiary)",
          borderTop: "1px solid var(--border-hairline)",
        }}
      >
        {isMac
          ? isEn
            ? "Updates the running Dock & App Switcher icon immediately and restores automatically on next launch."
            : "切换后即时更新运行期 Dock 与 Cmd+Tab 图标，下次启动自动恢复所选样式。"
          : isEn
            ? "Syncs the running window icon and system tray icon immediately and persists across launches."
            : "切换后即时同步窗口与系统托盘图标，并在下次启动时自动恢复。"}
      </div>
    </section>
  );
}
