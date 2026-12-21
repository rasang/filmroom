# Filmroom 新胶片片边：电影与反转，证据及制作门槛

只覆盖 SpektraLab 新增的 **19 电影负片 + 25 反转片**。同名产品可能有不同代、不同胶宽或不同片边印字；以导入参数的技术表对应的产品/年代为准。盒子、暗盒、裁掉片边的成片、不可读的图不是片边证据。摄影师/档案扫描只用于观察；重绘不复制图像像素、不采样为绝对色值。记录以下等级：

- **实片**：作者/机构实片照片或扫描可读产品字或对应边码。仍记录是否缺另一轨、缺连续周期、未知冲扫。
- **图例**：原厂说明该排法或给示意。可以锁文字、结构；不能确定真实字形/相位/色值。
- **规格**：仅确认品种/标识。未找到可核验、匹配格式的实片。不要接入假的 stock-specific 边。
- **同卷别名**：数字模型是另一个版本，不是新物理胶卷。可复用既有、格式匹配的物理资产。

## 来源与结构

- [Kodak 原厂电影片历史](https://www.kodak.com/en/motion/page/chronology-of-film/)、[电影识别代码表](https://www.kodak.com/en/motion/page/keykode-id-table/)、[35 mm 新旧排法图](https://www.kodak.com/content/products-brochures/Film/post-production-35mm-keycode-diagram.pdf)、[原厂年份读法含真实 5217 印字示例](https://www.kodak.com/content/products-brochures/Film/Guide-to-Identifying-Year-of-Manufacture-for-KODAK-Motion-Picture-Films.pdf#page=3)。35 mm 每尺 64 孔，中间 32 孔同尺数，参考零格点和索引短横各有独立位置。1997 旧例用字母年码，不能替成 2009 式四位数字年。照片 135 只截电影连续条的一段，不应套 25/25A。
- [FUJIFILM 电影原厂手册，35 mm 印字图页](https://vfxcamdb.com/wp-content/uploads/2015/06/fujifilm_motion_picture_film_manual.pdf#page=35) 和 [同手册可搜索版，逐款 Edge markings](https://manualzz.com/doc/29420674/fujifilm-motion-picture-film-manual)。FUJI 是 MR Code，例：8573 的工厂名为 FUJI 500，标识 FN73，人与机器字段不同于 Kodak，不应写成 “FUJI ETERNA 500T” 或伪造条码。
- [FUJIFILM 专业胶卷数据手册 AF3‑207U §1‑3](https://asset.fujifilm.com/www/ca/files/2020-04/9cdee030ab7fc76bbcfddbcd38650038/ProfessionalFilmDataGuide.pdf#page=9)：富士反转片识别、135/120/220 格式区分；其中 RAP 示意仅证明同族资料，非每款胶卷实片。
- [Kodak 原厂 2003 专业目录 135/120 Ektachrome 印字](https://filmcolors.org/wp-content/uploads/2025/11/2003KodakProfessionalCatalog_L9.pdf#page=91)：135 暗盒外轨图例是 E100G；35 mm 盘片例是 EPN；120/220 同为 E100G，非 135 拉伸。135 字样约每 2 英寸出现；盒装样式的卷号在 1 与 2 之间。 [下一页 Kodachrome 外轨图](https://filmcolors.org/wp-content/uploads/2025/11/2003KodakProfessionalCatalog_L9.pdf#page=92) 是 PKR 64，不可转写为 KR/KM/KL。
- 既有 Filmroom `CandidateBorderDefinitions.kt` 的 Fuji 35 mm 反转模板是 1520×1400 straight-alpha lossless WebP；中心 1440×960 (36×24)，孔在 alpha 中，反转孔白是呈现规则。Cinema 旧资产中假“25”是样式遗留；不得当作 KEYKODE 验证。同属电影负片也不可跨 Kodak / Fuji 换文本当作新素材。120 下应用当前独立 rails 和带裁窗的架构，不能从 135 扩充或假填全卷。

## 19 电影负片：按导入 ID

| Profile ID | 35mm 产品 / 厂家边码 | 证据 |
|---|---|---|
| kodak_vision2_50d | 5201 / EK | 规格，未核实片边实物；别用 EXR 5245/KK 或 Vision3 5203/ER。 |
| kodak_vision2_100t | 5212 / EM | 规格，未核实片边实物。 |
| kodak_vision2_200t | 5217 / EL | 原厂年份指南有可读 EASTMAN、5217、2009 的下边印字片段；无完整两边。 |
| kodak_vision2_250d | 5205 / EQ | 规格，未核实片边实物；不是 Vision3 5207/EN。 |
| kodak_vision2_500t | 5218 / EH | 规格，未核实片边实物；不是 Vision3 5219/EJ。 |
| kodak_vision2_expression_500t | 5229 / EB | 规格，Expression 不可沿用普通 5218。 |
| kodak_vision_200t | 5274 / KZ | 原厂识别表及历史 H‑1 一致；KV 属于 2244、5244 等，不能借用。未核实完整片边实物。 |
| kodak_vision_250d | 5246 / KI | 原厂手册用 KI 图示；不可拿 16 mm 用到 35 mm，完整配对片边待找。 |
| kodak_vision_320t | 5277 / KQ | 原厂识别表及历史 H‑1 一致；未核实完整片边实物。 |
| kodak_vision_500t | 5279 / KU | [Jay Holben 同一负片的三段实扫](https://commons.wikimedia.org/wiki/File:Keykode-edgecode.jpg)，[原厂 H‑1‑5279 标记说明](https://125px.com/docs/motionpicture/kodak/5279.pdf#page=2)。是一侧分三段，不是三卷、三边或可直接拼接的母带。库源注明色彩未校准。 |
| kodak_vision_500t_5263 | 5263 / EE | 规格，不能用 5279/KU 或 Vision2 5218/EH。 |
| kodak_vision_800t | 5289 / KR | 原厂识别表及历史 H‑1 一致；现行表也把 KR 用于 2374，须读取完整 5289 标记。 |
| fujifilm_eterna_250 | 8553 / FN53 / FUJI 250 | 规格，35 mm 轨道实物待找。 |
| fujifilm_eterna_250d | 8563 / FN63 / FUJI 250D | 规格；不能用 Vivid 250D 8546 或 16mm 8663 裁边测试。 |
| fujifilm_f_64d | 8522 / FN22 / FUJI F-64D | 规格，不是 Fuji 64T 照相反转。 |
| fujifilm_reala_500d | 8592 / FN92 / FUJI 500D | 规格，不能用 Superia Reala 照相边。 |
| fujifilm_eterna_vivid_160 | 8543 / FN43 / FUJI 160 | 规格，不是 FUJI VIVID160 的暗盒文字。 |
| fujifilm_eterna_400 | 8583 / FN83 / FUJI 400 | 规格，不能用照相 Fujicolor 400。 |
| fujifilm_eterna_500 | 8573 / FN73 / FUJI 500 | 原厂有完整制度示意，不等于全周期实片；别和 Vivid 500 8547 混用。 |

## 25 反转：按导入 ID

| Profile ID | 身份/边印辨别 | 证据 |
|---|---|---|
| kodak_ektachrome_64 | EPR | Kodak 专业目录规格，非 EPY。 |
| kodak_ektachrome_64t | EPY | Kodak 专业目录规格，非 EPR 或 FUJI 64T。 |
| kodak_ektachrome_100_plus | EPP | Kodak 目录规格，非 EPN 或现版 E100。 |
| kodak_ektachrome_e100vs | E100VS | Kodak 目录及 E‑163 规格；未核实实际颜色/字排。 |
| kodak_ektachrome_e100g | E100G | Kodak 135、120 图例。[Mamiya 相机原厂展示的 120 片带](https://ianbfoto.com/downloads/Brochures/Mamiya_RZ67Pro-IID_Brochure%20English.pdf#page=8)有清晰品牌，帧数 41–43 与 Kodak 常规 120 表不同，不据此确定自然卷相位。 |
| kodak_ektachrome_e200 | E200 | Kodak 目录规格，非旧 EPD 200。 |
| kodak_ektachrome_160t | EPT | Kodak 目录规格。 |
| kodak_ektachrome_320t | EPJ | Kodak 目录规格。 |
| kodak_ektachrome_400x | EPL | Kodak 目录规格，不是 Elite Chrome 400。 |
| kodak_ektachrome_p1600 | EPH | Kodak 目录规格。 |
| kodak_elite_chrome_extra_color_100 | EBX 产品代号候选 | 需另核当年代成片边；不要把 E100VS 字排贴上去。 |
| kodak_elite_chrome_200 | ED 产品代号候选 | 需另核成片边；不要套 E200。 |
| kodak_elite_chrome_400 | EL 产品代号候选 | 需另核成片边；与用途完全不同的 Kodak VISION2 5217 的 EL 不能混。 |
| kodak_kodachrome_25 | KM / PKM 按消费/专业版 | Kodak 系列规格；未核实当前模型对应的具体两轨，不能直接从 PKR 替字符。 |
| kodak_kodachrome_200 | KL / PKL 按消费/专业版 | Kodak 系列规格；未核实实物确切代和两轨。 |
| kodak_ektachrome_e100_2 | 2018 E‑4000 / E100 | **同卷数字模型**；[135 E100 原作者翻拍可见边字与齿孔](https://blog.zerob13.com/log/reproduction_with_500_rmb_lens/)，与已有 Kodak E100 资产同物理家族，#2 不印在片边。 |
| kodak_ektachrome_100d_7294 | 35mm **5294** / EA，16mm 7294 | [Kodak 100D 原厂说明](https://www.kodak.com/content/products-brochures/motion-picture/KODAK-EKTACHROME-100D-5294-7294-technical-information.pdf#page=2)，正常 E‑6 后参考点/印字及条码可见但不保证机读，不能使用静态 E100 照相片边。 |
| fujifilm_velvia_50 | **RVP**，2005 AF3‑207U 对应旧版 | **实片 + 原厂图**，下节详述。不能改成后来重发的 RVP50。 |
| fujifilm_velvia_100f | RVP100F | Fuji 规格，不是 RVP100。 |
| fujifilm_astia_100f | RAP100F | Fuji 规格及 RAP 家族图，不能拿 [展示台上的 Astia 100](https://note.com/monoroy/n/n44c6cb64c422) 证明 100F。 |
| fujifilm_provia_400f | RHPIII | Fuji 规格，不能用 RXP/400X 或 Provia 100F/RDPIII。 |
| fujifilm_64t_type_ii | RTPII | Fuji 规格，非后来 T64 或 Kodak EPY。 |
| fujifilm_sensia_100 | RA | Fuji 规格；具体 emulsion 与片边待实片。 |
| fujifilm_sensia_200 | RM | Fuji 规格；具体 emulsion 与片边待实片。 |
| fujifilm_sensia_400 | RH | Fuji 规格，不是 RHPIII。 |

## 已制作的可审阅试样：旧 Velvia / RVP

- [Holly Gilman 自冲过期 RVP](https://www.35mmc.com/20/01/2022/a-year-in-slide-film-part-2-developing-by-holly-gilman/) 的[原作者实片截图](https://www.35mmc.com/wp-content/uploads/2023/09/7-16-1024x909.jpg) 清楚显示左沿金黄色点阵 FUJI RVP。这张肖像裁图只有一轨的一部分；没有齿孔，不拿它推出孔形或 135 两边的位置。
- [135 画格参考：Ken Rockwell 自己的图](https://www.kenrockwell.com/tech/crop-factor.htm)，[CMU 课程中引用的带双齿孔图](https://imaging.cs.cmu.edu/15-463/2017_fall/lectures/lecture15.pdf#page=65) 保留 FUJI RVP、35/35A 和箭头；图作画幅示意，是否原始无编辑扫描无法核证。只作几何交叉参考。印字材质不从此薄弱参考借像素。
- [FUJI AF3-960E §14](https://asset.fujifilm.com/www/us/files/2020-03/64873257f4644939d7bd75d95600a561/AF3-960E.pdf#page=4) 独立明确旧 RVP 135 上轨重复 FUJI RVP、下轨整数/箭头半格；旧 120 是另一个图，两轨布局不能从后来的 RVP50 120 图复制。
- [后来版本 FUJI RVP50 的清晰原作者照片](https://bbs.kakaku.com/bbs/10104510222/SortID%3D7812925/) / [原图](https://bbsimg01.kakaku.k-img.com/images/smartphone/icv/55171_l.jpg) 在同一带可读 5/5A/6；[后版原厂图](https://asset.fujifilm.com/www/in/files/2020-07/fcc8016d9ffc8503faacbc39c9b827c4/films_velvia-50_datasheet_01.pdf#page=6)。仅用于区分，不拿其文字、颜色替换旧版。
- `build_velvia.py` 可重跑。以仓库已选 Velvia 100 作为清洁材质供体和成品位置，移除原 100/25 标记并重画旧 RVP 点阵和边码；原 WebP 未改，边光不取自任何外部图片。最下层橙黄色是查阅目标真实片后给现有渲染调性选的示意色，非测量值。同样保留全部 aperture、齿孔 alpha 和外侧孔位。已比对原层 alpha 全等、像素改动限定外轨、编解码 RGBA 全等。供审阅，没有接入正式运行时或发布。
