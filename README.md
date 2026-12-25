<div align="center">

# Filmroom

**Android 上的胶片暗房**

123 款胶片模拟 · 7 款相纸 · 3 款电影拷贝片

照片在手机上处理。无需注册，没有广告。

**简体中文** · [English](README.en.md) · [日本語](README.ja.md) · [한국어](README.ko.md)

[下载 APK](https://github.com/rasang/filmroom/releases/latest) · [更新记录](https://github.com/rasang/filmroom/releases) · [开始使用](#开始使用) · [界面与样片](#界面与样片) · [格式支持](#格式支持) · [开发指南](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## 安装

需要运行 Android 10 或更高版本的 64 位 ARM 设备。

首次打开时，Filmroom 会按系统语言预选简体中文、英语、日语或韩语。其他语言默认选英语。点「继续」确认，以后可以在「设置」里更改。

<details>
<summary>从旧版升级</summary>

从 0.1.17 起，签名相同就能直接覆盖安装。使用 0.1.16 或更早版本时，需[先卸载旧版](docs/RELEASE_0_1_17.md)。卸载会清除应用内的编辑设置、临时照片和待导出任务。已存到相册或下载目录的照片会保留。

</details>

## 开始使用

1. 点「导入」，从相册选一张照片。RAW 文件请用「从文件选择照片/RAW」打开。
2. 上滑展开胶卷列表，用同一张照片比较不同胶卷的色调。点选胶卷后，还能看到颗粒、柔光和光晕的效果。
3. 照片偏暗就调高「亮度」，颗粒太重就调低「颗粒强度」。点右下角的「对比原片」查看变化。
4. 点「导出」，选格式、尺寸和色彩空间。Filmroom 会另存一份，保留原图。中断的任务可以在「导出列表」里继续。

### 选胶卷和相纸

胶卷可以按类型或品牌筛选。如果颜色太浓，打开「按风格分组」，从「淡彩」里挑一卷试试。

长按胶卷，可以查感光度、冲洗工艺，也可以读读它的故事。左右滑动翻看其他胶卷，点「选用这卷」才会换卷。长按相纸或电影拷贝片也能看详情。

<p align="center">
  <a href="docs/images/showcase/film-story-zh.webp"><img src="docs/images/showcase/film-story-zh.webp" width="34%" align="top" alt="Kodak Gold 200 详情卡" /></a>
  <a href="docs/images/showcase/paper-story-zh.webp"><img src="docs/images/showcase/paper-story-zh.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II 详情卡" /></a>
</p>

<sub>[胶卷插画](docs/film-story-artwork.md) · [相纸和电影拷贝片资料](docs/print-stories.md)</sub>

**为什么照片看起来像底片？** 「直扫」会保留负片上的颜色。把「成像方式」切到「印相」，就能看到冲印效果。反转片只用「直扫」，直接显示正像。

### 构图与片边

在「构图」里裁剪、调平或选画幅。打开「片边」，点预览图换样式，再改印字、序号和日期。编辑同一张照片时，Filmroom 会分别记住 135 和 120 上次选用的画幅。

| 规格 | 画幅 | 片边样式 |
| --- | --- | --- |
| 135 | 标准、半格、XPan | 6 款 |
| 120 | 645、6×6、6×7、6×9、6×17 | 4 款 |

**只想加片边？** 把胶卷和相纸都设为「无」。如果找不到「无」，把胶卷筛选切回「全部」和「全部品牌」。按风格分组时，这个选项叫「无胶卷」。

如果「导出列表」提示旧片边已停用，重新打开原图，换一款片边再导出。

### RAW 镜头校正

「调整」底部的「配置文件校正」默认开启。Filmroom 优先读取照片里的镜头参数。部分机型缺少的参数可以从内置的 Lensfun 数据库补全。在「照片信息」里可以查看畸变、暗角和色差的校正情况。

## 保存和分享配方

在「配方」里保存当前设置。长按已保存的配方，就能分享二维码。

收到配方后，用相机扫码或从相册选取二维码，保存后点「应用」。

配方只包含编辑设置。用到另一张照片时，记得检查裁剪范围和手填的日期。[配方说明](docs/SAVED_PRESETS.md) · [二维码分享](docs/PRESET_QR_SHARING.md)

## 观片台与取景器

在编辑页顶部打开 Live Photo，选「观片台」或「取景器」。按住照片重播，点「导出」保存为实况照片。要导出静态照片，把动效切回「无」。

| 观片台 | 取景器 |
| --- | --- |
| [![观片台](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![取景器](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>上方预览无声，点图可播放 MP4。[演示素材说明](docs/assets/effects/README.md)</sub>

也可以从导出记录打开动效，选好尺寸，另存为 MP4 或实况照片。部分手机或相册无法播放实况照片，发给别人时用 MP4 更稳妥。[实况照片兼容性](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)

## 格式支持

| 导入 | 支持范围 |
| --- | --- |
| JPEG、PNG | PNG 的透明区域会填成白色。 |
| [HEIC](docs/HEIC_IMPORT.md) | 可导入部分 8 位 HEVC 静态照片，具体取决于手机的解码能力。P3 照片会转为 sRGB。 |
| [DNG](third-party/adobe-dng-sdk/README.md) | 支持原始传感器数据、线性和单色 DNG，包括用 JPEG XL 压缩的文件。 |
| [相机 RAW](codecs/README.md) | NEF、CR2、CR3、ARW、ORF、ORI、PEF、[RAF](docs/FUJIFILM_RAF.md)、RW2。具体支持情况取决于机型和拍摄模式。 |
| 实况照片 | 可导入部分内嵌视频的 JPEG，以及部分 vivo 手机分开保存的照片和视频。视频单独存放时，可能需要授权访问视频。 |

RAW（含 DNG）和 HEIC 的导入上限为 5200 万像素。CR3 支持部分单张拍摄的 RAW 和 C-RAW 文件。PEF 不支持像素位移合成。处理大图时请留出足够的内存和临时存储空间。

| 导出 | 用途 |
| --- | --- |
| JPEG | 日常分享。质量可选 1–100，默认 95。 |
| Ultra HDR JPEG | 支持 HDR 的设备和相册能显示更多高光细节，其他相册会显示普通 JPEG。 |
| 8 位 PNG | 无损保存，适合后续排版或编辑。 |
| 16 位 TIFF | 方便继续调色，文件较大。 |
| MP4、实况照片 | 保存观片台或取景器动效。 |

JPEG 和 PNG 保存在「暗房」相册，TIFF 保存在「下载/暗房」。导出 SDR 照片时可选 sRGB、Display P3 或 Adobe RGB (1998)。

成片可能保留原图的 **GPS 位置和作者信息**，公开分享前请检查[照片元数据](docs/EXPORT_METADATA.md)。

## 界面与样片

以下截图和样片由用户提供。部分界面和片边样式来自早期版本。

### 编辑与导出

<p align="center">
  <a href="docs/images/showcase/editor.webp"><img src="docs/images/showcase/editor.webp" width="36%" align="top" alt="照片编辑" /></a>
  <a href="docs/images/showcase/export-queue.webp"><img src="docs/images/showcase/export-queue.webp" width="36%" align="top" alt="后台导出队列" /></a>
</p>

### 无片边

<p align="center">
  <a href="docs/images/showcase/unframed-sunset.webp"><img src="docs/images/showcase/unframed-sunset.webp" width="31%" align="top" alt="车窗外的落日" /></a>
  <a href="docs/images/showcase/unframed-city.webp"><img src="docs/images/showcase/unframed-city.webp" width="31%" align="top" alt="暮色中的城市道路" /></a>
  <a href="docs/images/showcase/unframed-station.webp"><img src="docs/images/showcase/unframed-station.webp" width="31%" align="top" alt="车站里的光影" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-blossoms.webp"><img src="docs/images/showcase/unframed-blossoms.webp" width="31%" align="top" alt="日光下的花枝" /></a>
  <a href="docs/images/showcase/unframed-sign.webp"><img src="docs/images/showcase/unframed-sign.webp" width="31%" align="top" alt="树荫间的标牌" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-escalator.webp"><img src="docs/images/showcase/unframed-escalator.webp" width="64%" align="top" alt="灯光下的扶梯" /></a>
</p>

### 带片边

<p align="center">
  <a href="docs/images/showcase/framed-scooters.webp"><img src="docs/images/showcase/framed-scooters.webp" width="31%" align="top" alt="路边的电动车" /></a>
  <a href="docs/images/showcase/framed-interior.webp"><img src="docs/images/showcase/framed-interior.webp" width="31%" align="top" alt="室内光影" /></a>
  <a href="docs/images/showcase/framed-garden.webp"><img src="docs/images/showcase/framed-garden.webp" width="31%" align="top" alt="树下的园景" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/framed-dog.webp"><img src="docs/images/showcase/framed-dog.webp" width="31%" align="top" alt="小狗" /></a>
  <a href="docs/images/showcase/framed-cat.webp"><img src="docs/images/showcase/framed-cat.webp" width="31%" align="top" alt="猫" /></a>
</p>

<sub>点图可放大。样片已缩小并移除元数据，保留原构图和色调。</sub>

## 备份与隐私

- 在「设置」里打开「应用备份」，点「导出备份」。ZIP 包含设置、配方、导出记录和照片链接，**不含照片文件**。备份未加密。换机时请单独转存原图和成片，恢复备份后可能需要重新授权访问照片。
- 编辑和导出都在手机上完成。Filmroom 会定期联网检查更新。你也可以在「设置」里手动检查。相机权限用于扫描配方二维码。
- 遇到问题，请在 [Issues](https://github.com/rasang/filmroom/issues) 写明应用版本、手机型号和复现步骤。如需附上日志，可从「诊断日志」分享脱敏后的文本文件。

## 开发与许可

Android 界面用 Kotlin 编写，通过 JNI 调用 Rust 图像引擎。自行构建请参考[开发指南](docs/DEVELOPMENT.md)。部分动效录音需[单独准备](docs/EFFECT_AUDIO_SETUP.md)。

胶片和相纸模拟基于 Andrea Volpato 的 [spektrafilm](https://github.com/andreavolpato/spektrafilm) 及其 Rust 移植版 [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs)。其中 [96 款胶片的数据](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt) 来自 Hanze Qiu 和其他贡献者共同开发的 [SpektraLab](https://github.com/JamesQiu2005/SpektraLab)。

代码采用 [GPL-3.0](LICENSE)，相关[胶片数据与 LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) 采用 CC BY-SA 4.0。其他组件见[许可声明](app/src/main/assets/licenses)和 [Material Symbols 图标声明](third-party/material-symbols-reset-settings/NOTICE.txt)。

[胶卷插画](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)由项目绘制，[片边](docs/FILM_STOCK_ARTWORK.md)根据实物资料重绘。商标归各自权利人所有，品牌名仅用于识别产品，不代表合作或背书。

This product includes DNG technology under license by Adobe.
