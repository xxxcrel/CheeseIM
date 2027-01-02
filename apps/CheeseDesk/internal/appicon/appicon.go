package appicon

import (
	"bytes"
	"embed"
	"image"
	"image/draw"
	"image/png"
	"net/http"
	"path"
	"strings"
)

// DefaultID 默认应用图标预设标识（深钴炭黑）。
const DefaultID = "obsidian"

const (
	// GroupClassic 经典配色系列（同源 3D 金丝带 C 标）。
	GroupClassic = "classic"
	// GroupStyle 材质风格系列（同轮廓 C 标材质演绎）。
	GroupStyle = "style"
)

// Preset 描述一款可切换的 CheeseDesk 应用图标元数据。
type Preset struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	NameEn        string `json:"nameEn"`
	Group         string `json:"group"`
	Description   string `json:"description"`
	DescriptionEn string `json:"descriptionEn"`
}

//go:embed presets/*.png
var presetFS embed.FS

//go:embed tray/*.png
var trayFS embed.FS

var catalog = []Preset{
	{
		ID:            "obsidian",
		Name:          "深钴炭黑",
		NameEn:        "Carbon Obsidian",
		Group:         GroupClassic,
		Description:   "经典炭黑渐变底色与暖金 C 标，百搭深浅桌面",
		DescriptionEn: "Classic obsidian slate backdrop with sculpted gold C",
	},
	{
		ID:            "espresso",
		Name:          "深焙焦糖",
		NameEn:        "Roasted Espresso",
		Group:         GroupClassic,
		Description:   "深焙焦糖棕渐变与暖金微光自然呼应",
		DescriptionEn: "Warm espresso gradient harmonizing with golden highlights",
	},
	{
		ID:            "cobalt",
		Name:          "皇家钴蓝",
		NameEn:        "Royal Cobalt",
		Group:         GroupClassic,
		Description:   "高对比度钴蓝底色，在深浅 Dock 均极具辨识度",
		DescriptionEn: "High-contrast royal cobalt backdrop for crisp visibility",
	},
	{
		ID:            "teal",
		Name:          "深松翠墨",
		NameEn:        "Deep Pine Teal",
		Group:         GroupClassic,
		Description:   "沉稳松绿渐变底色，柔和耐看适合长时办公",
		DescriptionEn: "Calm deep pine teal gradient balanced for daily focus",
	},
	{
		ID:            "liquid-glass",
		Name:          "液态玻璃",
		NameEn:        "Liquid Glass",
		Group:         GroupStyle,
		Description:   "半透明琥珀水晶折射质感，与液态玻璃界面呼应",
		DescriptionEn: "Translucent amber crystal glass crafted for Liquid Glass",
	},
	{
		ID:            "titanium",
		Name:          "钛金工艺",
		NameEn:        "Brushed Titanium",
		Group:         GroupStyle,
		Description:   "CNC 拉丝香槟钛金与深空黑阳极氧化底板",
		DescriptionEn: "CNC brushed champagne titanium over space-black aluminum",
	},
	{
		ID:            "neon",
		Name:          "暗夜流光",
		NameEn:        "Midnight Neon",
		Group:         GroupStyle,
		Description:   "午夜紫底色叠加折角内侧珊瑚粉微光",
		DescriptionEn: "Luminous amber ribbon with subtle coral inner-fold glow",
	},
	{
		ID:            "monochrome",
		Name:          "极简陶瓷",
		NameEn:        "Porcelain Mono",
		Group:         GroupStyle,
		Description:   "哑光瓷白浮雕与炭黑底色，纯净单色风格",
		DescriptionEn: "Matte porcelain white relief over minimal charcoal",
	},
}

var (
	validIDs  map[string]struct{}
	pngByID   map[string][]byte
	trayByID  map[string][]byte
)

func init() {
	validIDs = make(map[string]struct{}, len(catalog))
	pngByID = make(map[string][]byte, len(catalog))
	trayByID = make(map[string][]byte, len(catalog))
	for _, p := range catalog {
		validIDs[p.ID] = struct{}{}
		raw, err := presetFS.ReadFile("presets/" + p.ID + ".png")
		if err != nil {
			panic("appicon: missing embedded preset " + p.ID + ": " + err.Error())
		}
		pngByID[p.ID] = raw

		trayRaw, err := trayFS.ReadFile("tray/" + p.ID + ".png")
		if err != nil {
			panic("appicon: missing embedded tray icon " + p.ID + ": " + err.Error())
		}
		trayByID[p.ID] = trayRaw
	}
}

// List 返回所有内置应用图标预设的有序副本。
func List() []Preset {
	out := make([]Preset, len(catalog))
	copy(out, catalog)
	return out
}

// IsValid 判断给定图标标识是否为合法内置预设。
func IsValid(id string) bool {
	_, ok := validIDs[strings.TrimSpace(id)]
	return ok
}

// Normalize 规范化图标标识；空值或未知值统一回退为默认预设。
func Normalize(id string) string {
	clean := strings.TrimSpace(id)
	if _, ok := validIDs[clean]; ok {
		return clean
	}
	return DefaultID
}

// PNG 返回指定预设的 256×256 RGBA PNG 字节；非法标识自动回退为默认预设。
func PNG(id string) []byte {
	return pngByID[Normalize(id)]
}

// DockPNG 为 macOS Dock 与应用切换器保留透明边距，使可见底板约占画布宽度的 80%。
func DockPNG(id string) []byte {
	raw := PNG(id)
	icon, err := png.Decode(bytes.NewReader(raw))
	if err != nil {
		return raw
	}
	const inset = 29 // 256px 预设放入 314px 画布，可见底板约为 252px。
	bounds := icon.Bounds()
	canvas := image.NewNRGBA(image.Rect(0, 0, bounds.Dx()+2*inset, bounds.Dy()+2*inset))
	draw.Draw(canvas, bounds.Add(image.Pt(inset, inset)), icon, bounds.Min, draw.Src)
	var out bytes.Buffer
	if err := png.Encode(&out, canvas); err != nil {
		return raw
	}
	return out.Bytes()
}

// TrayPNG 返回指定预设的 64×64 RGBA PNG 托盘图标字节；非法标识自动回退为默认预设。
func TrayPNG(id string) []byte {
	return trayByID[Normalize(id)]
}

// Handler 返回按 /<id>.png 提供内置图标 PNG 的只读 HTTP 处理器，供 Wails Asset Middleware 复用单源资源。
func Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			http.Error(w, http.StatusText(http.StatusMethodNotAllowed), http.StatusMethodNotAllowed)
			return
		}
		base := path.Base(strings.TrimPrefix(r.URL.Path, "/"))
		if !strings.HasSuffix(base, ".png") {
			http.NotFound(w, r)
			return
		}
		id := strings.TrimSuffix(base, ".png")
		raw, ok := pngByID[id]
		if !ok {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "image/png")
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
		w.WriteHeader(http.StatusOK)
		if r.Method == http.MethodGet {
			_, _ = w.Write(raw)
		}
	})
}
