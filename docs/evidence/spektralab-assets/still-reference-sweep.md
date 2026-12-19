# Filmroom 新片种 135 实物片边：证据、制作与限制

基线：Filmroom `479ec7b`；SpektraLab `8c8a8802` 的 StockCatalog。清单见 `source-inventory-479ec7b.json`（95 项相机拍摄静态资料；排除相纸；18 项有同名 135 片边和路线，另外两项 push 是同物理乳剂候选、E100 #2 可能是测量批次、三款 Nexia 是 APS；余 69 项在此次基线未找到同名素材，另外 FP4 和 Superia 200 已构建候选。清单不是声明余项都已研究完。Superia 200 候选另列于下）。版权未确认的原图仅用于内部观察，不随素材或预览包分发。所有资产的 RGB/alpha 均重新绘制，未含外部照片像素或合成随机颗粒。

## A. 135 实物可读，图像候选已生成

### ILFORD FP4 PLUS 125

- [捷克国家技术博物馆 Plasy 展馆暗房工作坊](https://www.muzeum-plasy.cz/pro-navstevniky/aktuality/17-5-2025-tvurci-dilna-kompletni-kurz-klasicke-fotografie)的[原图](https://www.ntm.cz/file/698c01e7d28e91b559111cf03ac6bd19/11799/vyvolavanifilmu_ilustrace2023%28002%29.jpg)：JPEG 688×678。亲眼确认真负片、上下各八孔、上轨 `ILFORD FP4 PLUS` / `2658-12`、下轨数字 1/2/5/6 及箭头半格编号。采用同一条下方第一格的实物 5 / 5A；原始 aperture 角点 [43,421] [315,415] [322,596] [49,604]，投到标准逻辑画窗 [40,220]—[1480,1180] 后量孔位和条码的两排投影，分别手工绘制独立路径、条带和 16 个透明孔。没有把 HP5 的 25、型号字或条码冒用。
- [Ilford FP4 Plus 35mm](https://www.ilfordphoto.com/fp4-plus-35mm) 确认 135/120 规格，但不是这卷的印字或完整 120 图。135 采用正像展示的暗底与浅灰字，参照既有 HP5 A 的表现体系，不依照片实际 RGB 做色彩标定；另有同片种 Filmroom profile 在 D65 下的 base→Dmax 亮底暗字直扫**显示模型**。两种使用等同透明几何，白/黑孔由宿主独立指定。
- 已接入的正像和直扫显示模型、版本和 SHA256 见应用资产 `fixed135/spektralab-expansion.json`。条码仅视觉近似，不承诺解码。120 尚未重建。

### Fujicolor Superia 200 (CA-6)

- [c’t Digital Photography 22，2016，第 132 页](https://ftp.heise.de/ct/sonderhefte/us-photo/ct_digital_photography_22_2016.zinio.pdf#page=132) 的同名实际冲扫。内嵌 JPEG 对象 1847（697×214）。以垂直翻转恢复边字方向，不做左右镜像；亲眼读出 `S-200`、`CA-6`、`FUJI`、上下编号、不间断的细洋红线、较靠内断续绿线、下侧条码。候选使用同一张样本 17 段：真 aperture 角点 [234,34] [453,34] [453,181] [235,181]。临近 16A/17A 只在边缘出现截断残字；左/右裁去的印字不伪造。实拍顶部白色缺口不被认作工厂版式，去掉。不是日本/美国后期 Fujifilm 200，也不是 C200。
- [Gschwind 等 2017 原始论文 DOI](https://doi.org/10.5167/uzh-142330)（[作者上传全文](https://www.researchgate.net/publication/323163049_Color_negatives_at_the_demise_of_silver_halides)）独立阐明 S-200、CA-6、F80、FUJI、上/下轨箭头与序号、双色线、DX。该卷描述里不是每个画格含全部批次印字，因此未把 F80 或 FUJI 强塞入这一格。[富士原厂专业数据指南第 7 页](https://asset.fujifilm.com/www/us/files/2020-04/9cdee030ab7fc76bbcfddbcd38650038/ProfessionalFilmDataGuide.pdf#page=7) 列 135/110，不列 120，禁做 120 或将 110 打成 135。
- 冲扫原图仅观察。正像暖字属展示近似；直扫版是同款 Filmroom profile 的 D65 端点显示模型，洋红独立 M 与绿 C+Y 是边界选择，非准确实测曝光。未复用旧 C200、X-TRA 400 像素。

## B. 其余优先待核，不做假片边

| 组别 | 查到什么 | 决策 |
|---|---|---|
| Kodak Pro Image 100 | [Hillvale 原始商品拍摄](https://hillvale.com.au/products/kodak-pro-image-100-35mm)可见 135/36 盒/暗袋卷头、未冲洗卷头不能读厂家潜影边印字 | 先找完好已冲卷，不拿 Gold 200 或 Kodak Pro 100 冒用 |
| Kodak Plus-X 125 | [Minnesota Historical Society 1961–1962 接触印](https://storage.googleapis.com/mnhs-finding-aids-public/library/findaids/sv000593/pdfa/sv000593-00001.pdf#page=91)索引提示 KODAK PLUS X PAN FILM；与当前 F-4018 (2007) 仿真来源相差数十年，尚未逐像素核对原扫描 | 年代/感光乳剂系列仍需核对；不适用时按历史同族候选，不把旧版伪成同批 |
| Royal Gold 400 | [柯达 E-7007 资料转录](https://www.yumpu.com/en/document/view/18827549/kodak-royal-gold-400-film-rc-125px)；[标明 RC 135-24 的未开盒原照](https://www.ccstudio2380.com/listing/1399178398/vintage-kodak-royal-gold-400-color) | 确认规格、候选代码，不证明真实连续边字和条码相位 |
| Kodak Portra 160NC/VC、400NC/VC、100T、UC/Supra/Vericolor | 一般搜索混入现行 Portra、旧包装及无片边样张 | 分批次做，不凭相似名字换固定标签或色相 |
| Delta 100 等 Ilford 新增黑白、Fuji 老 Neopan | [Ilford 原厂 Delta 100](https://www.ilfordphoto.com/delta-100-professional-sheet-film)可确认规格而非完整影框旁的字印；手册的 120 编号不能移用于 135 | 等清晰底片；不替换 HP5 字样、箱号、DX，再宣称真实复原 |
| 160C、Reala、NPL、Superia 100/1600、现代 Fuji 200/400 | Fuji 厂家指南和非原载者样张的编号证据各不相同；OldRoll 界面的 PRO160C 是 App 显示，不能当实物 | 依同批实照逐款锁方向；Nexia A200 / 400 / 800 为 IX240 APS，不套 135 孔或 120 无孔版 |

## 宿主合同

两款均为 1520×1400 的 straight-alpha lossless WebP，画窗 [40,220,1480,1180)。正像和直扫显示模型的透明几何相同；白/黑孔由宿主独立指定。实际注册和哈希见 `fixed135/spektralab-expansion.json`。

### 本地原图的复核指纹（仅用于比对，不分发）

- FP4 博物馆 JPEG：`b796394998949f9a803cc21db29836766d34c4e1ad4e8981cc86b24eac0fcc17`
- Superia 200 P132 实拍 JPEG 对象：`d9298fa1beca65427bd53184784d134fb15809f8c79438f4f2669eeff61d6147`
- 杂志 PDF：`0eedc9c660bca7b63a255a6e62c928e7e81b4a5ee24d5541087aaa29e8e4283d`
- 归一固定物理齿距为 4.75 mm（190 px），保留样本中央相位。以 atlas 左端作零，FP4 中央上齿间 19.1875 mm，Superia 200 为 18.9375 mm。

补充筛查：TokyoShop 的[扫描服务原图](https://www.tokyoshop.com.ar/servicios/revelado-y-scan-fullframe)（600×479 正像）人工可读“18 / KODAK PRO 100”，但上下最外边（包括数字与条码下端）被裁。仅凭这一字符串无法区分历史 [Kodak Pro 100 / PRN 原厂资料](https://filmcolors.org/wp-content/uploads/2025/12/KODAK-Pro-Films_E-182.pdf) 和现行 Pro Image 100 的同样边印字。不可将该图同时拿来填两个 profile，也不可把缺口以现行 Portra 样板补齐。至此 Kodak 新款保持待证，而非制作误导性资产。
