<div align="center">

# Filmroom

**Android で楽しむフィルムシミュレーション**

フィルム 123 種類 · 印画紙 7 種類 · 映画用プリントフィルム 3 種類

写真はスマホの中で現像します。登録不要で、広告もありません。

[简体中文](README.md) · [English](README.en.md) · **日本語** · [한국어](README.ko.md)

[APK をダウンロード](https://github.com/rasang/filmroom/releases/latest) · [更新履歴](https://github.com/rasang/filmroom/releases) · [使い方](#写真を仕上げる) · [画面と作例](#画面と作例) · [対応形式](#対応形式) · [ビルド手順](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## インストール

Android 10 以降の 64 ビット ARM 端末に対応しています。

初回起動時は、端末の言語に合わせて日本語、中国語（簡体字）、英語、韓国語のいずれかが選ばれます。それ以外の言語では英語が選ばれます。「続ける」をタップして確定します。あとから「設定」で変更できます。

<details>
<summary>旧バージョンからの更新</summary>

0.1.17 以降は署名が同じなら上書きで更新できます。0.1.16 以前をお使いの場合は、[先に旧版をアンインストール](docs/RELEASE_0_1_17.md)してください。アプリ内の編集設定、一時保存した写真、書き出し待ちのデータは消えます。ギャラリーやダウンロードに保存した写真は残ります。

</details>

## 写真を仕上げる

1. 「読み込み」から写真を選びます。RAW の場合は「ファイルから写真／RAWを選択」を使います。
2. フィルムの一覧を上にスワイプすると、同じ写真で銘柄ごとの色合いを見比べられます。気になるフィルムをタップすると、粒子感や光のにじみ、ハレーションも確認できます。
3. 写真が暗ければ「明るさ」を上げ、粒子が目立ちすぎるときは「粒子の強さ」を下げます。右下の「元の写真と比較」で編集前の写真を確認できます。
4. 「書き出し」で形式、サイズ、色空間を選びます。元の写真を残して、仕上がった写真を別のファイルに保存します。途中で止まったときは「書き出しリスト」から再開できます。

### フィルムと印画紙の選び方

フィルムは種類やブランドで絞り込めます。色が濃すぎると感じたら、「スタイル別」をオンにして「淡い色」から選んでみてください。

フィルムを長押しすると、感度や現像方法、その銘柄にまつわる物語を読めます。左右にスワイプして見比べ、使いたい銘柄で「このフィルムを使う」をタップします。印画紙や映画用プリントフィルムも長押しで詳細を開けます。

<p align="center">
  <a href="docs/images/showcase/film-story-ja.webp"><img src="docs/images/showcase/film-story-ja.webp" width="34%" align="top" alt="Kodak Gold 200の詳細カード" /></a>
  <a href="docs/images/showcase/paper-story-ja.webp"><img src="docs/images/showcase/paper-story-ja.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type IIの詳細カード" /></a>
</p>

<sub>[フィルムのイラスト](docs/film-story-artwork.md) · [印画紙と映画用プリントフィルムの資料](docs/print-stories.md)</sub>

**色が反転して見えるときは**　「ダイレクトスキャン」ではネガの色がそのまま表示されます。「出力方式」を「プリント」に切り替えると、印画紙に焼き付けたときの色になります。リバーサルフィルムは「ダイレクトスキャン」専用で、色は反転しません。

### 構図とフィルム枠

「構図」で写真の切り抜きや傾きの調整、判型の選択ができます。「フィルム枠」のプレビューをタップして枠を選び、印字やコマ番号、日付を変更します。同じ写真で 135 と 120 を切り替えると、それぞれ前回選んだ判型に戻ります。

| フィルム | 判型 | 枠の種類 |
| --- | --- | --- |
| 135 | 標準、ハーフ、XPan | 6 種類 |
| 120 | 645、6×6、6×7、6×9、6×17 | 4 種類 |

**枠だけを付けるには**　フィルムと印画紙を両方とも「なし」にします。フィルムの一覧に「なし」が見当たらないときは、絞り込みを「すべて」と「全ブランド」に戻してください。「スタイル別」のときは「フィルムなし」と表示されます。

「書き出しリスト」で以前の枠が使えないと表示されたら、元の写真を開き直し、別の枠を選んで書き出してください。

### RAW のレンズ補正

「調整」の一番下にある「プロファイル補正」は初期設定でオンです。写真に記録されたレンズ情報を優先し、対応機種では不足分を内蔵の Lensfun データで補います。「写真情報」で歪曲、周辺減光、色収差のうち、どの補正が適用されたか確認できます。

## レシピの保存と共有

編集内容は「レシピ」に保存できます。保存したレシピを長押しすると、QR コードで共有できます。受け取ったコードはカメラで読み取るか、ギャラリーから画像を選びます。レシピを保存して「適用」をタップしてください。

レシピに写真は含まれません。別の写真に使うときは、トリミングの範囲と手入力した日付を確認してください。[レシピの仕様](docs/SAVED_PRESETS.md) · [QR コードの共有](docs/PRESET_QR_SHARING.md)

## ライトテーブルとファインダー

編集画面上部の Live Photo で「ライトテーブル」か「ファインダー」を選びます。写真を長押しするともう一度再生できます。「書き出し」で Live Photo として保存します。静止画で保存するには、エフェクトを「なし」に戻します。

| ライトテーブル | ファインダー |
| --- | --- |
| [![ライトテーブル](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![ファインダー](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>上のプレビューは無音です。タップすると MP4 が開きます。[デモの制作方法](docs/assets/effects/README.md)</sub>

書き出し履歴からエフェクトを開き、サイズを選んで MP4 や Live Photo として保存することもできます。[Live Photo を再生できるかどうか](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)は機種やギャラリーアプリによって異なります。ほかの端末に送るときは MP4 が便利です。

## 対応形式

| 読み込み | 対応範囲 |
| --- | --- |
| JPEG、PNG | PNG の透明部分は白くなります。 |
| [HEIC](docs/HEIC_IMPORT.md) | 端末でデコードできる一部の 8 ビット HEVC 静止画。P3 は sRGB に変換します。 |
| [DNG](third-party/adobe-dng-sdk/README.md) | モザイク形式、リニア、モノクロの DNG に対応。JPEG XL 圧縮にも対応しています。 |
| [カメラの RAW](codecs/README.md) | NEF、CR2、CR3、ARW、ORF、ORI、PEF、[RAF](docs/FUJIFILM_RAF.md)、RW2。機種や撮影モードによっては読み込めない場合があります。 |
| モーションフォト | 動画を含む一部の JPEG と、一部の vivo 端末で静止画と動画に分けて保存した写真。動画ファイルへのアクセス許可を求められることがあります。 |

RAW（DNG を含む）と HEIC の読み込みは 5,200 万画素までです。CR3 は単写の RAW と C-RAW の一部に対応します。PEF のピクセルシフト合成には未対応です。大きな写真の処理にはメモリと一時保存用の空き容量が必要です。

| 書き出し | 用途 |
| --- | --- |
| JPEG | 日常の共有に。画質は 1〜100 で、初期値は 95 です。 |
| Ultra HDR JPEG | 対応する画面とアプリでは明るい部分の階調がより豊かに見えます。それ以外では通常の JPEG として表示されます。 |
| 8 ビット PNG | レイアウト作業や再編集用に可逆圧縮で保存できます。 |
| 16 ビット TIFF | さらに色を調整する場合に向いています。ファイルは大きくなります。 |
| MP4、Live Photo | ライトテーブルやファインダーの動きを保存できます。 |

JPEG と PNG は「暗房」アルバム、TIFF は「ダウンロード/暗房」に保存されます。SDR 写真の色空間は sRGB、Display P3、Adobe RGB (1998) から選べます。

書き出した写真に元の **GPS 位置情報や撮影者名** が残ることがあります。公開前に[メタデータ](docs/EXPORT_METADATA.md)を確認してください。

## 画面と作例

ユーザーの皆さんから寄せられたスクリーンショットと作例です。一部の画面やフィルム枠は以前のバージョンのものです。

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

- 「設定」の「アプリのバックアップ」から、設定、レシピ、書き出し履歴、写真へのリンクを ZIP に保存できます。ZIP は暗号化されず、**写真ファイルは含まれません**。機種変更時は元の写真と書き出した写真を別途コピーしてください。復元後に写真へのアクセス許可を求められることがあります。
- 編集と書き出しは端末内で行います。一定期間が経つと、次の起動時にインターネット経由で更新を確認します。「設定」から手動でも確認できます。カメラはレシピの QR コードを読み取るときに使います。
- 不具合は [Issues](https://github.com/rasang/filmroom/issues) にアプリのバージョン、端末名、再現手順を添えてご報告ください。「診断ログ」から個人情報を除いたテキストを共有できます。

## 開発とライセンス

Android の画面は Kotlin で実装し、JNI 経由で Rust の画像処理エンジンを呼び出します。ネイティブライブラリの準備と署名は[ビルド手順](docs/DEVELOPMENT.md)をご覧ください。一部の[効果音](docs/EFFECT_AUDIO_SETUP.md)は別途用意してください。

フィルムと印画紙のシミュレーションは、Andrea Volpato 氏の [spektrafilm](https://github.com/andreavolpato/spektrafilm) と Rust 移植版の [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs) を基にしています。フィルム 96 種類のデータには Hanze Qiu 氏らの [SpektraLab](https://github.com/JamesQiu2005/SpektraLab) を使用しています。[データの出典](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt)

コードには [GPL-3.0](LICENSE)、対象の[フィルムデータと LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) には CC BY-SA 4.0 が適用されます。[その他のライセンス](app/src/main/assets/licenses) · [Material Symbols](third-party/material-symbols-reset-settings/NOTICE.txt)

[フィルムのイラスト](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)は本プロジェクトで制作し、[フィルム枠](docs/FILM_STOCK_ARTWORK.md)は実物の資料を参考に描きました。商標は各権利者に帰属します。製品名は識別のために使用しており、各社との提携や推奨を示すものではありません。

This product includes DNG technology under license by Adobe.
