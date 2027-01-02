export interface AvatarTone {
  bg: string;
  fg: string;
}

const AVATAR_TONES: AvatarTone[] = [
  { bg: "#e0ecff", fg: "#1e40af" },
  { bg: "#dcfce7", fg: "#166534" },
  { bg: "#fef3c7", fg: "#92400e" },
  { bg: "#e0f2fe", fg: "#075985" },
  { bg: "#ede9fe", fg: "#5b21b6" },
  { bg: "#ffe4e6", fg: "#9f1239" },
  { bg: "#e7e5e4", fg: "#44403c" },
  { bg: "#ccfbf1", fg: "#115e59" },
];

export function getAvatarTone(seed: string): AvatarTone {
  const s = seed.trim() || "cheese";
  let hash = 0;
  for (let i = 0; i < s.length; i++) {
    hash = (hash * 31 + s.charCodeAt(i)) >>> 0;
  }
  return AVATAR_TONES[hash % AVATAR_TONES.length];
}

export function getInitials(label: string): string {
  const clean = label.trim();
  if (!clean) return "?";
  const chars = Array.from(clean);
  if (/[\u4e00-\u9fa5]/.test(chars[0])) {
    return chars.slice(-2).join("");
  }
  if (/^\d+$/.test(clean) && clean.length >= 4) {
    return clean.slice(-2);
  }
  const words = clean.split(/[\s_-]+/).filter(Boolean);
  if (words.length >= 2) {
    return (words[0][0] + words[1][0]).toUpperCase();
  }
  return clean.slice(0, 2).toUpperCase();
}
