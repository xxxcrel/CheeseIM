import wallpaperAlpine from "../assets/wallpapers/wallpaper-alpine.svg";
import wallpaperArch from "../assets/wallpapers/wallpaper-arch.svg";
import wallpaperDune from "../assets/wallpapers/wallpaper-dune.jpg";
import wallpaperFjord from "../assets/wallpapers/wallpaper-fjord.jpg";
import wallpaperForest from "../assets/wallpapers/wallpaper-forest.jpg";
import wallpaperMist from "../assets/wallpapers/wallpaper-mist.jpg";
import wallpaperOcean from "../assets/wallpapers/wallpaper-ocean.svg";
import wallpaperStone from "../assets/wallpapers/wallpaper-stone.jpg";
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
  /** 深色基底标志，用于登录标题对比度与遮罩强度自适应 */
  isDarkSurface?: boolean;
}

export const WALLPAPER_PRESETS: WallpaperPreset[] = [
  // 8 张精选静谧壁纸
  {
    id: "mist",
    category: "photo",
    label: "晨雾山影",
    subtitle: "柔和石青薄雾",
    imageUrl: wallpaperMist,
    previewCss: `url("${wallpaperMist}") center / cover no-repeat`,
  },
  {
    id: "dune",
    category: "photo",
    label: "琥珀沙丘",
    subtitle: "晨光暖沙曲线",
    imageUrl: wallpaperDune,
    previewCss: `url("${wallpaperDune}") center / cover no-repeat`,
  },
  {
    id: "forest",
    category: "photo",
    label: "云雾松林",
    subtitle: "静谧雾岚针叶林",
    imageUrl: wallpaperForest,
    previewCss: `url("${wallpaperForest}") center / cover no-repeat`,
  },
  {
    id: "stone",
    category: "photo",
    label: "静影石庭",
    subtitle: "暖石墙面晨光影",
    imageUrl: wallpaperStone,
    previewCss: `url("${wallpaperStone}") center / cover no-repeat`,
  },
  {
    id: "fjord",
    category: "photo",
    label: "冰川峡湾",
    subtitle: "暮蓝静水山影",
    imageUrl: wallpaperFjord,
    previewCss: `url("${wallpaperFjord}") center / cover no-repeat`,
    isDarkSurface: true,
  },
  {
    id: "arch",
    category: "photo",
    label: "建筑斜光",
    subtitle: "清水混凝土晨光",
    imageUrl: wallpaperArch,
    previewCss: `url("${wallpaperArch}") center / cover no-repeat`,
  },
  {
    id: "alpine",
    category: "photo",
    label: "暮蓝雪岭",
    subtitle: "静谧高海拔山脊",
    imageUrl: wallpaperAlpine,
    previewCss: `url("${wallpaperAlpine}") center / cover no-repeat`,
    isDarkSurface: true,
  },
  {
    id: "ocean",
    category: "photo",
    label: "静夜海面",
    subtitle: "深蓝微光地平线",
    imageUrl: wallpaperOcean,
    previewCss: `url("${wallpaperOcean}") center / cover no-repeat`,
    isDarkSurface: true,
  },

  // 3 套 GPU 友好动态效果背景
  {
    id: "dyn-beam",
    category: "dynamic",
    label: "曜石光束",
    subtitle: "柔和顶光呼吸",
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

  // 5 套精选纯色画布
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

const VALID_IDS = new Set<string>(["none", ...WALLPAPER_PRESETS.map((p) => p.id)]);

export function normalizeWallpaperMode(raw: unknown, fallback: WallpaperMode = "mist"): WallpaperMode {
  if (raw === "solid") return "solid-mist";
  if (typeof raw === "string" && VALID_IDS.has(raw)) {
    return raw as WallpaperMode;
  }
  return fallback;
}

export function getWallpaperPreset(id?: WallpaperMode): WallpaperPreset {
  return WALLPAPER_PRESETS.find((p) => p.id === id) ?? WALLPAPER_PRESETS[0];
}

export function nextWallpaperMode(current?: WallpaperMode): WallpaperMode {
  const idx = WALLPAPER_PRESETS.findIndex((p) => p.id === current);
  if (idx < 0) return WALLPAPER_PRESETS[0].id;
  return WALLPAPER_PRESETS[(idx + 1) % WALLPAPER_PRESETS.length].id;
}
