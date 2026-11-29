# 品牌图标

图形：云朵形电视机 + 对勾。云 = StudyCloud，电视机 = 电视端，对勾 = 答题通过、解锁时长。

| 颜色 | 值 | 来源 |
|---|---|---|
| 底色 | `#1F5FD6` | 管理后台 `--color-accent`，TV 端 `ic_launcher_background` |
| 图形 | `#FFFFFF` | |
| 对勾 | `#FFB300` | TV 端 `focus_ring` |

## 文件

| 文件 | 用途 |
|---|---|
| `icon.svg` | 主图标源文件（108 viewBox，方形全幅） |
| `icon-512.png` | 应用商店 512×512 图标 |
| `tv_banner.svg` | Leanback 横幅源文件（320×180，含文字，字体依赖本机 Segoe UI / 微软雅黑） |

## 已落地的位置

- TV 端：`app/src/main/res/drawable/ic_launcher.xml`（API 23–25 全幅矢量）、
  `drawable-anydpi-v26/ic_launcher.xml` + `drawable/ic_launcher_foreground.xml`（API 26+ 自适应图标，图形收在 66dp 安全区内）、
  `drawable-xhdpi/tv_banner.png`（横幅由 `tv_banner.svg` 栅格化，矢量 drawable 不支持文字）。
- 管理后台：`public/favicon.svg`（圆角版），`index.html` 已声明 `<link rel="icon">`，页头也引用同一文件。

改图形时改 `icon.svg` 里的路径，再同步到上面几处；横幅重新栅格化即可。
