import type { WallpaperMode } from "../types/im";

export type WallpaperCategory = "photo" | "solid" | "dynamic";

export interface WallpaperPreset {
  id: WallpaperMode;
  category: WallpaperCategory;
  label: string;
  subtitle: string;
  imageUrl?: string;
  solidColor?: string;
  previewCss: string;
  /** 深色舞台默认更适合的基底类型，用于智能调节遮罩强度 */
  isDarkSurface?: boolean;
}

export const WALLPAPER_PRESETS: WallpaperPreset[] = [
  // 4 张精选静谧摄影壁纸
  {
    id: "mist",
    category: "photo",
    label: "晨雾山影",
    subtitle: "柔和石青薄雾",
    imageUrl: "/wallpaper-mist.jpg",
    previewCss: 'url("/wallpaper-mist.jpg") center / cover no-repeat',
  },
  {
    id: "arch",
    category: "photo",
    label: "建筑斜光",
    subtitle: "清水混凝土晨光",
    imageUrl: "/wallpaper-arch.svg",
    previewCss: 'url("/wallpaper-arch.svg") center / cover no-repeat',
  },
  {
    id: "alpine",
    category: "photo",
    label: "暮蓝雪岭",
    subtitle: "静谧高海拔山脊",
    imageUrl: "/wallpaper-alpine.svg",
    previewCss: 'url("/wallpaper-alpine.svg") center / cover no-repeat',
    isDarkSurface: true,
  },
  {
    id: "ocean",
    category: "photo",
    label: "静夜海面",
    subtitle: "深蓝微光地平线",
    imageUrl: "/wallpaper-ocean.svg",
    previewCss: 'url("/wallpaper-ocean.svg") center / cover no-repeat',
    isDarkSurface: true,
  },

  // 3 套 GPU 友好动态效果背景
  {
    id: "dyn-beam",
    category: "dynamic",
    label: "曜石光束",
    subtitle: "QuotaView 顶光呼吸",
    previewCss:
      "radial-gradient(ellipse 80% 65% at 50% -10%, rgba(147, 197, 253, 0.55), transparent 70%), linear-gradient(180deg, #0b0f19 0%, #050608 100%)",
    isDarkSurface: true,
  },
  {
    id: "dyn-aurora",
    category: "dynamic",
    label: "静谧极光",
    subtitle: "低饱和慢速流光",
    previewCss:
      "radial-gradient(circle at 22% 24%, rgba(56, 189, 248, 0.42), transparent 55%), radial-gradient(circle at 78% 72%, rgba(52, 211, 153, 0.34), transparent 55%), #0a0f18",
    isDarkSurface: true,
  },
  {
    id: "dyn-grid",
    category: "dynamic",
    label: "精密点阵",
    subtitle: "工程网格与呼吸顶光",
    previewCss:
      "radial-gradient(ellipse 75% 55% at 50% 0%, rgba(99, 134, 246, 0.32), transparent 70%), radial-gradient(rgba(255,255,255,0.16) 1px, transparent 1px) 0 0 / 12px 12px, #090b10",
    isDarkSurface: true,
  },

  // 5 套精选纯色配置
  {
    id: "solid-obsidian",
    category: "solid",
    label: "曜石黑",
    subtitle: "#06070b",
    solidColor: "#06070b",
    previewCss: "#06070b",
    isDarkSurface: true,
  },
  {
    id: "solid-slate",
    category: "solid",
    label: "深岩灰",
    subtitle: "#141821",
    solidColor: "#141821",
    previewCss: "#141821",
    isDarkSurface: true,
  },
  {
    id: "solid-mist",
    category: "solid",
    label: "石青雾",
    subtitle: "#e4e9f0",
    solidColor: "#e4e9f0",
    previewCss: "#e4e9f0",
  },
  {
    id: "solid-paper",
    category: "solid",
    label: "暖石纸",
    subtitle: "#ece9e2",
    solidColor: "#ece9e2",
    previewCss: "#ece9e2",
  },
  {
    id: "solid-sage",
    category: "solid",
    label: "松霜灰",
    subtitle: "#e2ebe7",
    solidColor: "#e2ebe7",
    previewCss: "#e2ebe7",
  },
];

const VALID_IDS = new Set<string>(WALLPAPER_PRESETS.map((p) => p.id));

export function normalizeWallpaperMode(raw: unknown): WallpaperMode {
  if (raw === "solid") return "solid-mist";
  if (typeof raw === "string" && VALID_IDS.has(raw)) {
    return raw as WallpaperMode;
  }
  return "mist";
}

export function getWallpaperPreset(id: WallpaperMode): WallpaperPreset {
  return WALLPAPER_PRESETS.find((p) => p.id === id) ?? WALLPAPER_PRESETS[0];
}

export function nextWallpaperMode(current: WallpaperMode): WallpaperMode {
  const idx = WALLPAPER_PRESETS.findIndex((p) => p.id === current);
  if (idx < 0) return WALLPAPER_PRESETS[0].id;
  return WALLPAPER_PRESETS[(idx + 1) % WALLPAPER_PRESETS.length].id;
}
