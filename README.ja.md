<div align="center">

# Filmroom

**Android のための写真暗室**

フィルム 123 種類 · 印画紙 7 種類 · 映画用プリントフィルム 3 種類

写真の現像はスマホの中で完結します。アカウント登録は不要で、広告もありません。

[简体中文](README.md) · [English](README.en.md) · **日本語** · [한국어](README.ko.md)

[APK をダウンロード](https://github.com/rasang/filmroom/releases/latest) · [更新履歴](#インストールと更新履歴) · [使い方](#写真を仕上げる) · [画面と作例](#画面と作例) · [対応形式](#対応形式) · [ビルド手順](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## インストールと更新履歴

[正式版 0.1.23](https://github.com/rasang/filmroom/releases/tag/v0.1.23) は Android 10 以降の 64 ビット ARM 端末に対応しています。「設定」で日本語、簡体字中国語、英語、韓国語を切り替えられます。

| バージョン | 主な変更点 |
| --- | --- |
| [0.1.23](docs/releases/0.1.23.md) | フィルムを 96 種類追加し、一覧を全画面で表示できるようにしました。フィルム枠の印字、コマ番号、日付を編集できます。Ultra HDR JPEG の書き出しと、Live Photo や動画のサイズ選択にも対応しました。 |
| [0.1.22.2](docs/releases/0.1.22.2.md) | DNG の読み込みに Adobe DNG SDK を採用。RAW の周辺減光と色収差を補正できます。編集画面から Live Photo をプレビューして書き出せます。 |
| [0.1.22.1](docs/RELEASE_0_1_22_1.md) | Vulkan で書き出しを高速化できる端末が増えました。大きな写真にハレーションを加える際のメモリ使用量も抑えました。 |
| [0.1.22](docs/RELEASE_0_1_22.md) | 一部の vivo 端末で静止画と動画に分けて保存された Live Photo を読み込めます。エフェクトのプレビューで大きさや余白がずれる問題を修正しました。 |

0.1.17 以降は署名が同じなら上書きで更新できます。0.1.16 以前をお使いの場合は、[先に旧版をアンインストール](docs/RELEASE_0_1_17.md)してください。アプリ内の編集設定、一時保存した写真、書き出し待ちのデータは消えます。ギャラリーやダウンロードに保存した写真は残ります。

### 開発版

以下は 0.1.23 のリリース後に [`dev`](https://github.com/rasang/filmroom/tree/dev) に加わった変更です。

- 一覧を開くと、編集中の写真で**フィルムごとの色合いを比較**できます。気になるものをタップすると、粒子や光のにじみ、ハレーションまで確認できます。
- 横一列の表示でも全画面でも、**フィルムを長押し**すると詳細カードが開きます。印画紙、映画用プリントフィルム、「なし」にもカードがあります。左右にスワイプして見比べ、枠の外をタップするか「戻る」で閉じると、選択は元のままです。変更するには「このフィルムを使う」をタップします。
- 写真を読み込むと、まず小さな画像を表示し、空きメモリに応じて**プレビューの解像度を上げます**。大きな写真の処理では GPU の計算結果を再利用します。

<p align="center">
  <a href="docs/images/showcase/film-story-ja.webp"><img src="docs/images/showcase/film-story-ja.webp" width="34%" align="top" alt="Kodak Gold 200の詳細カード" /></a>
  <a href="docs/images/showcase/paper-story-ja.webp"><img src="docs/images/showcase/paper-story-ja.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type IIの詳細カード" /></a>
</p>

<sub>[フィルム](docs/film-story-artwork.md)と[印画紙](docs/print-stories.md)の詳細カード。画像をタップすると拡大できます。</sub>

開発版では旧式のフィルム枠を削除しました。書き出し時に枠が使えないと表示されたら、元の写真を開き直し、新しい枠を選んで書き出してください。

## 写真を仕上げる

1. 「読み込み」から写真を選びます。RAW の場合は「ファイルから写真／RAWを選択」を使います。
2. フィルムの一覧を上にスワイプして、種類やブランドで絞り込みます。使いたいフィルムをタップしてください。フィルムを使わずに編集する場合は「なし」を選びます。
3. 露出、粒子、ハレーションを調整し、「元の写真と比較」で仕上がりを確認します。トリミングや傾きの調整は「構図」で行います。
4. 「書き出し」で形式、サイズ、色空間を選びます。写真は別ファイルで保存されます。途中で止まった場合は、書き出しの一覧から再開できます。

**ネガフィルムを選ぶと色が反転するのはなぜ？** 「ダイレクトスキャン」ではネガの色がそのまま見えます。「プリント」に切り替え、印画紙か映画用プリントフィルムを選ぶとポジ画像になります。リバーサルフィルムでは「ダイレクトスキャン」のみ使えます。

### 構図とフィルム枠

「構図」で判型を選び、「フィルム枠」のプレビューをタップして枠のデザインを選びます。印字、コマ番号、日付も変更できます。同じ写真で 135 と 120 を切り替えると、それぞれ前回選んだ判型に戻ります。

| フィルム | 判型 | 枠の種類 |
| --- | --- | --- |
| 135 | 標準、ハーフ、XPan | 6 種類 |
| 120 | 645、6×6、6×7、6×9、6×17 | 4 種類 |

### RAW のレンズ補正

「調整」の一番下にある「プロファイル補正」は初期設定でオンです。写真に記録されたレンズ情報を優先し、対応機種では不足分を内蔵の Lensfun データで補います。「写真情報」で歪曲、周辺減光、色収差のうち、どの補正が適用されたか確認できます。

## レシピと写真のエフェクト

編集内容は「レシピ」に保存できます。保存したレシピを長押しすると QR コードで共有できます。受け取ったコードをカメラで読み取るかギャラリーから選び、保存後に「適用」をタップします。レシピに写真は含まれません。別の写真に使うときは、トリミングの範囲と手入力した日付を確認してください。[レシピの仕様](docs/SAVED_PRESETS.md) · [QR コードの共有](docs/PRESET_QR_SHARING.md)

### ライトテーブルとファインダー

編集画面上部の Live Photo で「ライトテーブル」か「ファインダー」を選びます。写真を長押しすると再生できます。「書き出し」で Live Photo として保存します。静止画で保存するには、エフェクトを「なし」に戻します。

| ライトテーブル | ファインダー |
| --- | --- |
| [![ライトテーブル](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![ファインダー](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>上のプレビューは無音です。タップすると MP4 が開きます。[デモの制作方法](docs/assets/effects/README.md)</sub>

書き出し履歴からエフェクトを開き、MP4 や Live Photo として保存することもできます。書き出し画面で仕上がりの縦横のピクセル数を確認できます。[Live Photo の再生](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)は機種やギャラリーアプリに左右されるので、ほかの端末に送るときは MP4 が便利です。

## 対応形式

| 読み込み | 対応範囲 |
| --- | --- |
| JPEG、PNG | PNG の透明部分は白くなります。 |
| [HEIC](docs/HEIC_IMPORT.md) | 端末でデコードできる一部の 8 ビット HEVC 静止画。P3 は sRGB に変換します。 |
| [DNG](third-party/adobe-dng-sdk/README.md) | Adobe DNG SDK 1.7.1 でモザイク形式、リニア、モノクロの DNG を読み込みます。JPEG XL 圧縮にも対応しています。 |
| [カメラの RAW](codecs/README.md) | NEF、CR2、CR3、ARW、ORF、ORI、PEF、[RAF](docs/FUJIFILM_RAF.md)、RW2。機種や撮影モードによっては読み込めない場合があります。 |
| モーションフォト | 動画を含む一部の JPEG と、vivo の一部の静止画・動画ペア。別ファイルの動画を読む際はアクセス許可を求めることがあります。 |

RAW（DNG を含む）と HEIC の読み込みは 5,200 万画素までです。CR3 は単写の RAW と C-RAW の一部に対応します。PEF のピクセルシフト合成には未対応です。大きな写真の処理にはメモリと一時保存用の空き容量が必要です。

| 書き出し | 用途 |
| --- | --- |
| JPEG | 日常の共有に。画質は 1〜100 で、初期値は 95 です。 |
| Ultra HDR JPEG | 対応する画面とアプリでは明るい部分の階調がより豊かに見えます。それ以外では通常の JPEG として表示されます。 |
| 8 ビット PNG | レイアウト作業や再編集用に可逆圧縮で保存できます。 |
| 16 ビット TIFF | さらに色を調整する場合に向いています。ファイルは大きくなります。 |
| MP4、Live Photo | ライトテーブルやファインダーの動きを保存できます。 |

JPEG と PNG は「暗房」アルバム、TIFF は「ダウンロード/暗房」に保存されます。SDR 写真の色空間は sRGB、Display P3、Adobe RGB (1998) から選べます。書き出した写真に元の **GPS 位置情報や撮影者名** が残ることがあります。公開前に[メタデータ](docs/EXPORT_METADATA.md)を確認してください。

## 画面と作例

ユーザーから寄せられた画面と作例です。旧版のため、現在の画面やフィルム枠とは一部異なります。

### 編集と書き出し

<p align="center">
  <a href="docs/images/showcase/editor.webp"><img src="docs/images/showcase/editor.webp" width="36%" align="top" alt="写真の編集画面" /></a>
  <a href="docs/images/showcase/export-queue.webp"><img src="docs/images/showcase/export-queue.webp" width="36%" align="top" alt="書き出しの待ち行列" /></a>
</p>

### 枠なし

<p align="center">
  <a href="docs/images/showcase/unframed-sunset.webp"><img src="docs/images/showcase/unframed-sunset.webp" width="31%" align="top" alt="車窓から見た夕日" /></a>
  <a href="docs/images/showcase/unframed-city.webp"><img src="docs/images/showcase/unframed-city.webp" width="31%" align="top" alt="夕暮れの街路" /></a>
  <a href="docs/images/showcase/unframed-station.webp"><img src="docs/images/showcase/unframed-station.webp" width="31%" align="top" alt="駅の光と影" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-blossoms.webp"><img src="docs/images/showcase/unframed-blossoms.webp" width="31%" align="top" alt="日の光を浴びる花" /></a>
  <a href="docs/images/showcase/unframed-sign.webp"><img src="docs/images/showcase/unframed-sign.webp" width="31%" align="top" alt="木陰の看板" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-escalator.webp"><img src="docs/images/showcase/unframed-escalator.webp" width="64%" align="top" alt="照明に照らされたエスカレーター" /></a>
</p>

### フィルム枠あり

<p align="center">
  <a href="docs/images/showcase/framed-scooters.webp"><img src="docs/images/showcase/framed-scooters.webp" width="31%" align="top" alt="道端に並ぶスクーター" /></a>
  <a href="docs/images/showcase/framed-interior.webp"><img src="docs/images/showcase/framed-interior.webp" width="31%" align="top" alt="室内の光と影" /></a>
  <a href="docs/images/showcase/framed-garden.webp"><img src="docs/images/showcase/framed-garden.webp" width="31%" align="top" alt="木立に囲まれた庭" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/framed-dog.webp"><img src="docs/images/showcase/framed-dog.webp" width="31%" align="top" alt="犬" /></a>
  <a href="docs/images/showcase/framed-cat.webp"><img src="docs/images/showcase/framed-cat.webp" width="31%" align="top" alt="猫" /></a>
</p>

<sub>画像をタップすると拡大できます。作例は構図と色をそのままに、掲載用に縮小してメタデータを削除しました。</sub>

## バックアップとプライバシー

- 「設定」の「アプリのバックアップ」から、設定、レシピ、書き出し履歴、写真へのリンクを ZIP に保存できます。ZIP は暗号化されず、**写真ファイルは含まれません**。機種変更時は元の写真と書き出した写真を別途コピーしてください。復元後にアクセス許可が必要になる場合があります。
- 編集と書き出しは端末内で行います。一定期間が経つと、次の起動時にインターネット経由で更新を確認します。「設定」から手動でも確認できます。カメラはレシピの QR コードを読み取るときに使います。
- 不具合は [Issues](https://github.com/rasang/filmroom/issues) にアプリのバージョン、端末名、再現手順を添えてご報告ください。「診断ログ」から個人情報を除いたテキストを共有できます。

## 開発とライセンス

Android の画面は Kotlin で実装し、JNI 経由で Rust の画像処理エンジンを呼び出します。ネイティブライブラリの準備と署名は[ビルド手順](docs/DEVELOPMENT.md)をご覧ください。一部の[効果音](docs/EFFECT_AUDIO_SETUP.md)は別途用意してください。

フィルムと印画紙のシミュレーションは、Andrea Volpato 氏の [spektrafilm](https://github.com/andreavolpato/spektrafilm) と Rust 移植版の [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs) を基にしています。0.1.23 で追加した 96 種類のフィルムデータは、Hanze Qiu 氏らの [SpektraLab](https://github.com/JamesQiu2005/SpektraLab) に由来します。[データの出典](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt)

コードには [GPL-3.0](LICENSE)、対象の[フィルムデータと LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) には CC BY-SA 4.0 が適用されます。[その他のライセンス](app/src/main/assets/licenses) · [Material Symbols](third-party/material-symbols-reset-settings/NOTICE.txt)

[フィルムのイラスト](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)は本プロジェクトで制作し、[フィルム枠](docs/FILM_STOCK_ARTWORK.md)は実物の資料を参考に描きました。商標は各権利者に帰属します。製品名は識別のために使用しており、各社との提携や推奨を示すものではありません。

This product includes DNG technology under license by Adobe.
