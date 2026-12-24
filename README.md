<div align="center">

# Filmroom

**Android 上的胶片暗房**

123 款胶片模拟 · 7 款相纸 · 3 款电影拷贝片

照片在手机上处理，无需注册，没有广告。

**简体中文** · [English](README.en.md) · [日本語](README.ja.md) · [한국어](README.ko.md)

[下载 APK](https://github.com/rasang/filmroom/releases/latest) · [最近更新](#安装与版本) · [开始使用](#开始使用) · [界面与样片](#界面与样片) · [格式支持](#格式支持) · [开发指南](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## 安装与版本

[正式版 0.1.23](https://github.com/rasang/filmroom/releases/tag/v0.1.23) 适用于 Android 10 及以上的 64 位 ARM 设备。可在设置里切换简体中文、英语、日语和韩语。

| 正式版 | 主要变化 |
| --- | --- |
| [0.1.23](docs/releases/0.1.23.md) | 新增 96 款胶片模拟，可全屏选卷、自定义片边印字、序号和日期。支持导出 Ultra HDR JPEG，实况照片和视频可选尺寸。 |
| [0.1.22.2](docs/releases/0.1.22.2.md) | DNG 改用 Adobe DNG SDK 解码。RAW 照片可校正暗角和色差。编辑页支持预览和导出实况照片。 |
| [0.1.22.1](docs/RELEASE_0_1_22_1.md) | 更多手机可用 Vulkan 加速导出。给大图加光晕时更省内存。 |
| [0.1.22](docs/RELEASE_0_1_22.md) | 部分 vivo 手机把实况照片存成一张图和一段视频，现在可以一起导入。修复了动效预览大小和留白异常。 |

从 0.1.17 起，使用相同签名的正式版可以直接覆盖安装。0.1.16 及更早版本需[先卸载再安装](docs/RELEASE_0_1_17.md)。卸载会清除应用内的编辑设置、临时照片和导出队列，已保存到相册或下载目录的成片会保留。

### 开发版

以下功能在 0.1.23 发布后加入 [`dev`](https://github.com/rasang/filmroom/tree/dev) 分支。

- 展开胶卷列表，就能用当前照片**比较各款胶卷的色调**。选中后再看颗粒、柔光和光晕的完整效果。
- **长按胶卷看详情**，列表展开或收起都可以。相纸、电影拷贝片和「无」也有卡片。左右滑动翻看，点卡片外或按返回键关闭，不会换卷。想用哪一卷，就点「选用这卷」。
- 导入照片后先显示小图，再根据可用内存**提高预览清晰度**。GPU 处理大图时减少了重复计算。

<p align="center">
  <a href="docs/images/showcase/film-story-zh.webp"><img src="docs/images/showcase/film-story-zh.webp" width="34%" align="top" alt="Kodak Gold 200详情卡" /></a>
  <a href="docs/images/showcase/paper-story-zh.webp"><img src="docs/images/showcase/paper-story-zh.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II详情卡" /></a>
</p>

<sub>新版[胶卷](docs/film-story-artwork.md)和[印相材料](docs/print-stories.md)详情卡。点图可看大图。</sub>

开发版已移除旧版片边素材。若导出队列提示片边已停用，请重新打开原图，选好新片边再导出。

## 开始使用

1. 点「导入」，从相册选照片。RAW 文件请选「从文件选择照片/RAW」。
2. 上滑展开胶卷列表，按类型或品牌筛选，点选胶卷。只想调色或加片边，可以选「无」。
3. 调整曝光、颗粒和光晕，点「对比原片」查看变化。想裁剪或调平，打开「构图」。
4. 点「导出」，选格式、尺寸和色域。导出会另存新文件，保留原图。若任务中断，可在导出队列中手动继续。

**选了负片，为什么颜色反了？** 「直扫」保留底片上的颜色。用负片时，选「印相」再挑一款相纸或电影拷贝片，就能看到正像。反转片只支持「直扫」。

### 构图与片边

在「构图」里选画幅，点「片边」里的预览图换样式，还可以改印字、序号和日期。同一张照片切换 135 和 120 时，会分别记住上次选好的画幅。

| 规格 | 画幅 | 片边样式 |
| --- | --- | --- |
| 135 | 标准、半格、XPan | 6 款 |
| 120 | 645、6×6、6×7、6×9、6×17 | 4 款 |

### RAW 镜头校正

「调整」最下方的「配置文件校正」默认开启。应用优先读取原片里的镜头参数，部分机型还可用内置的 Lensfun 数据补齐缺项。打开「照片信息」，能看到畸变、暗角和色差校正中哪些已生效。

## 配方与照片动效

在「配方」里保存当前设置。长按已保存的配方可分享二维码。收到二维码后，用相机扫码或从相册选图，保存后点「应用」。配方只带编辑参数，换照片时记得检查裁剪范围和手动设置的日期。[配方说明](docs/SAVED_PRESETS.md) · [二维码分享](docs/PRESET_QR_SHARING.md)

### 观片台与取景器

在编辑页顶部打开 Live Photo，选「观片台」或「取景器」，按住照片重播。点「导出」保存实况照片。要导出静态照片，先把动效切回「无」。

| 观片台 | 取景器 |
| --- | --- |
| [![观片台](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![取景器](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>点击上方的无声预览可打开 MP4。[演示素材说明](docs/assets/effects/README.md)</sub>

也可以从导出记录打开动效，另存为 MP4 或实况照片。导出时可选尺寸，窗口会显示预计的宽高。部分手机或相册无法播放实况照片，跨设备分享时建议用 MP4。[实况兼容性](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)

## 格式支持

| 导入 | 支持范围 |
| --- | --- |
| JPEG、PNG | PNG 透明区域会铺上白底。 |
| [HEIC](docs/HEIC_IMPORT.md) | 支持部分 8 位 HEVC 静态照片，取决于手机的解码能力。P3 会转为 sRGB。 |
| [DNG](third-party/adobe-dng-sdk/README.md) | Adobe DNG SDK 1.7.1，支持原始传感器数据、线性和单色 DNG，包括 JPEG XL 压缩的 DNG。 |
| [相机 RAW](codecs/README.md) | NEF、CR2、CR3、ARW、ORF、ORI、PEF、[RAF](docs/FUJIFILM_RAF.md)、RW2。具体支持情况取决于机型和拍摄模式。 |
| 实况照片 | 支持部分内嵌视频的 JPEG 和部分 vivo 双文件实况照片。视频单独存放时，可能需要授权访问视频。 |

RAW（含 DNG）和 HEIC 的导入上限为 5200 万像素。CR3 支持部分单张 RAW 和 C-RAW，PEF 暂不支持像素位移合成。处理大图需要额外的可用内存和临时存储空间。

| 导出 | 用途 |
| --- | --- |
| JPEG | 日常分享。质量可选 1–100，默认 95。 |
| Ultra HDR JPEG | 在支持 HDR 的设备和相册里显示更多高光细节，其他相册可看普通 JPEG。 |
| 8 位 PNG | 无损保存，适合后续排版或编辑。 |
| 16 位 TIFF | 方便继续调色，文件较大。 |
| MP4、实况照片 | 保存观片台或取景器动效。 |

JPEG 和 PNG 保存在「暗房」相册，TIFF 保存在「下载/暗房」。SDR 照片可选 sRGB、Display P3 或 Adobe RGB (1998)。导出时可能保留原片中的 **GPS 位置和作者信息**，公开分享前请检查[照片元数据](docs/EXPORT_METADATA.md)。

## 界面与样片

截图和照片来自用户。截图与片边样式取自早期版本，现有模板会有差别。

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

<sub>点图可查看大图。展示用照片保留完整构图，已缩小并移除元数据，未另行调色。</sub>

## 备份与隐私

- 打开「设置」里的「应用备份」，点「导出备份」生成 ZIP。备份含设置、配方、导出记录和照片链接，**不含原图和成片文件**。ZIP 未加密。换机时请另存照片，导入备份后可能要重新授权。
- 编辑和导出都在本机完成。应用会定期在启动时联网检查更新，也可以在设置里手动检查。相机权限用于扫描配方二维码。
- 遇到问题，可在 [Issues](https://github.com/rasang/filmroom/issues) 写明应用版本、手机型号和复现步骤。需要附日志时，从「诊断日志」手动分享脱敏后的 TXT。

## 开发与许可

Android 界面用 Kotlin 编写，通过 JNI 调用 Rust 图像引擎。自行构建前请按[开发指南](docs/DEVELOPMENT.md)准备原生库和签名。部分动效录音需[单独准备](docs/EFFECT_AUDIO_SETUP.md)。

胶片和相纸模拟基于 Andrea Volpato 的 [spektrafilm](https://github.com/andreavolpato/spektrafilm) 和 Rust 移植版 [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs)。0.1.23 新增的 96 款胶片数据来自 Hanze Qiu 和其他贡献者的 [SpektraLab](https://github.com/JamesQiu2005/SpektraLab)，详见[数据来源](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt)。

代码采用 [GPL-3.0](LICENSE)，相关[胶片数据与 LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) 采用 CC BY-SA 4.0。其他组件见[许可声明](app/src/main/assets/licenses)和 [Material Symbols 图标声明](third-party/material-symbols-reset-settings/NOTICE.txt)。

[胶卷插画](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)由项目绘制，[片边](docs/FILM_STOCK_ARTWORK.md)根据实物资料重绘。商标归各自权利人所有，品牌名仅用于识别产品，不代表合作或背书。

This product includes DNG technology under license by Adobe.
