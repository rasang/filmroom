<div align="center">

# Filmroom

**안드로이드용 필름 암실**

필름 123종 · 인화지 7종 · 영화용 프린트 필름 3종

사진은 휴대폰에서 처리합니다. 회원 가입이 필요 없고 광고도 없습니다.

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md) · **한국어**

[APK 다운로드](https://github.com/rasang/filmroom/releases/latest) · [업데이트 내역](https://github.com/rasang/filmroom/releases) · [사용법](#첫-사진-편집하기) · [화면과 예시 사진](#화면과-예시-사진) · [지원 형식](#지원-형식) · [빌드 방법](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## 설치

안드로이드 10 이상이 설치된 64비트 ARM 기기에서 사용할 수 있습니다.

처음 앱을 열면 휴대폰 언어에 따라 한국어, 중국어 간체, 영어, 일본어 중 하나가 미리 선택됩니다. 그 외 언어는 영어가 기본값입니다. 원하는 언어를 확인한 뒤 ‘계속’을 누르세요. 나중에 ‘설정’에서 바꿀 수 있습니다.

<details>
<summary>이전 버전에서 업데이트하기</summary>

0.1.17부터는 서명이 같으면 기존 앱을 지우지 않고 업데이트할 수 있습니다. 0.1.16 이하 버전은 [기존 앱을 먼저 삭제](docs/RELEASE_0_1_17.md)해 주세요. 앱을 삭제하면 편집 설정과 임시 사진, 내보내기 목록에 남은 작업이 사라집니다. 갤러리나 다운로드 폴더에 저장한 사진은 그대로 남습니다.

</details>

## 첫 사진 편집하기

1. ‘가져오기’를 눌러 갤러리에서 사진을 고르세요. RAW 파일은 ‘파일에서 사진/RAW 선택’으로 불러옵니다.
2. 필름 목록을 위로 밀어 같은 사진으로 필름별 색감을 비교해 보세요. 필름을 누르면 입자와 디퓨전, 할레이션까지 확인할 수 있습니다.
3. 사진이 어두우면 ‘밝기’를 올리고 입자가 너무 도드라지면 ‘입자 강도’를 낮춰 보세요. 오른쪽 아래의 ‘원본과 비교’를 누르면 편집 전 사진이 보입니다.
4. ‘내보내기’에서 형식과 크기, 색 공간을 고르세요. 원본은 그대로 두고 새 파일로 저장합니다. 작업이 중단되면 ‘내보내기 목록’에서 이어서 진행할 수 있습니다.

### 필름과 인화지 고르기

필름을 종류나 브랜드별로 찾아볼 수 있습니다. 색이 너무 진하면 ‘스타일별 그룹화’를 켜고 ‘옅은 색감’에 있는 필름을 골라 보세요.

필름을 길게 누르면 감도와 현상 방법, 필름에 얽힌 이야기가 나옵니다. 카드를 좌우로 넘겨 봐도 선택은 바뀌지 않습니다. 마음에 드는 필름이 있으면 ‘필름 선택’을 누르세요. 인화지나 영화용 프린트 필름도 길게 누르면 자세한 설명이 나옵니다.

<p align="center">
  <a href="docs/images/showcase/film-story-ko.webp"><img src="docs/images/showcase/film-story-ko.webp" width="34%" align="top" alt="Kodak Gold 200 상세 카드" /></a>
  <a href="docs/images/showcase/paper-story-ko.webp"><img src="docs/images/showcase/paper-story-ko.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II 상세 카드" /></a>
</p>

<sub>[필름 일러스트](docs/film-story-artwork.md) · [인화지와 영화용 프린트 필름 자료](docs/print-stories.md)</sub>

**색이 반대로 보이나요?** 네거티브 필름을 ‘직접 스캔’하면 색이 반전된 채로 보입니다. ‘이미지 형성 방식’을 ‘인화’로 바꾸면 인화한 사진처럼 보입니다. 리버설 필름은 ‘직접 스캔’만 지원하며 색이 반전되지 않습니다.

### 구도와 필름 테두리

‘구도’에서 사진을 자르거나 수평을 맞추고 판형을 고르세요. ‘필름 테두리’의 미리보기를 누르면 테두리 모양을 바꿀 수 있습니다. 각인과 프레임 번호, 날짜도 바꿀 수 있습니다. 같은 사진에서 135와 120을 오가면 각 규격에서 마지막으로 고른 판형이 유지됩니다.

| 필름 규격 | 판형 | 테두리 |
| --- | --- | --- |
| 135 | 표준, 하프, XPan | 6종 |
| 120 | 645, 6×6, 6×7, 6×9, 6×17 | 4종 |

**테두리만 넣고 싶다면** 필름과 인화지를 모두 ‘없음’으로 설정하세요. 필름 목록에 ‘없음’이 보이지 않으면 ‘전체’와 ‘모든 브랜드’를 선택하세요. ‘스타일별 그룹화’를 켜면 ‘필름 없음’으로 표시됩니다.

‘내보내기 목록’에 이전 테두리를 사용할 수 없다고 나오면 원본을 다시 열고 다른 테두리를 골라 내보내세요.

### RAW 렌즈 보정

‘조정’ 맨 아래에 있는 ‘프로파일 보정’은 기본으로 켜져 있습니다. 사진에 기록된 렌즈 정보를 먼저 쓰고, 일부 기종에서는 부족한 정보를 앱에 내장된 Lensfun 데이터로 보완합니다. ‘사진 정보’에서 왜곡, 비네팅, 색수차 중 어떤 보정이 적용됐는지 확인할 수 있습니다.

## 레시피 저장과 공유

‘레시피’에서 편집 설정을 저장하세요. 저장한 레시피를 길게 누르면 QR 코드로 공유할 수 있습니다. 받은 코드는 카메라로 스캔하거나 갤러리에서 이미지를 고른 뒤 레시피를 저장하고 ‘적용’을 누르세요.

레시피에는 편집 설정만 담깁니다. 다른 사진에 쓸 때는 자르기 영역과 직접 입력한 날짜를 확인하세요. [레시피 안내](docs/SAVED_PRESETS.md) · [QR 코드 공유](docs/PRESET_QR_SHARING.md)

## 라이트 테이블과 뷰파인더

편집 화면 상단에서 Live Photo를 열고 ‘라이트 테이블’이나 ‘뷰파인더’를 고르세요. 사진을 길게 누르면 효과가 다시 재생됩니다. ‘내보내기’를 누르면 Live Photo로 저장됩니다. 일반 사진으로 저장하려면 효과를 ‘없음’으로 바꾸세요.

| 라이트 테이블 | 뷰파인더 |
| --- | --- |
| [![라이트 테이블](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![뷰파인더](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>위 미리보기에는 소리가 없습니다. 누르면 MP4가 열립니다. [예시 영상 제작 방법](docs/assets/effects/README.md)</sub>

내보내기 기록에서도 효과를 열어 크기를 고른 뒤 MP4나 Live Photo로 저장할 수 있습니다. 기기와 갤러리 앱에 따라 [Live Photo 지원 여부](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)가 다릅니다. 다른 기기로 보낼 때는 MP4가 편합니다.

## 지원 형식

| 가져오기 | 지원 범위 |
| --- | --- |
| JPEG, PNG | PNG의 투명한 부분은 흰색으로 채웁니다. |
| [HEIC](docs/HEIC_IMPORT.md) | 기기에서 디코딩할 수 있는 일부 8비트 HEVC 정지 이미지. P3는 sRGB로 변환합니다. |
| [DNG](third-party/adobe-dng-sdk/README.md) | 모자이크, 선형, 흑백 DNG를 읽습니다. JPEG XL로 압축한 DNG도 지원합니다. |
| [카메라 RAW](codecs/README.md) | NEF, CR2, CR3, ARW, ORF, ORI, PEF, [RAF](docs/FUJIFILM_RAF.md), RW2. 카메라 기종과 촬영 방식에 따라 지원 범위가 다릅니다. |
| 모션 포토 | 동영상이 포함된 일부 JPEG와 일부 vivo 기기에서 사진과 동영상을 따로 저장한 모션 포토를 지원합니다. 동영상 파일을 따로 읽을 때는 접근 권한을 요청할 수 있습니다. |

RAW(DNG 포함)와 HEIC는 최대 5,200만 화소까지 불러올 수 있습니다. CR3는 단일 촬영한 RAW와 C-RAW 중 일부를 지원합니다. 픽셀 시프트로 합성한 PEF는 지원하지 않습니다. 큰 사진을 처리하려면 메모리와 임시 저장 공간에 여유가 있어야 합니다.

| 내보내기 | 용도 |
| --- | --- |
| JPEG | 일상적인 사진 공유에 적합합니다. 품질은 1~100 사이에서 고를 수 있고 기본값은 95입니다. |
| Ultra HDR JPEG | HDR을 지원하는 화면과 앱에서는 밝은 부분의 디테일이 더 잘 보입니다. 그 외에는 일반 JPEG로 표시됩니다. |
| 8비트 PNG | 사진을 다시 편집하거나 지면에 배치할 때 무손실로 저장할 수 있습니다. |
| 16비트 TIFF | 색을 더 세밀하게 보정할 때 유용합니다. 파일 크기가 큽니다. |
| MP4, Live Photo | 라이트 테이블이나 뷰파인더 효과를 저장합니다. |

JPEG와 PNG는 갤러리의 ‘暗房’ 앨범에, TIFF는 ‘다운로드/暗房’에 저장됩니다. SDR 사진의 색 공간은 sRGB, Display P3, Adobe RGB (1998) 중에서 선택할 수 있습니다.

내보낸 사진에 원본의 **GPS 좌표와 촬영자 정보**가 남을 수 있으니 공개하기 전에 [메타데이터](docs/EXPORT_METADATA.md)를 확인하세요.

## 화면과 예시 사진

사용자들이 보내 주신 화면과 사진입니다. 일부 화면과 필름 테두리는 이전 버전의 모습입니다.

### 편집과 내보내기

<p align="center">
  <a href="docs/images/showcase/editor.webp"><img src="docs/images/showcase/editor.webp" width="36%" align="top" alt="사진 편집 화면" /></a>
  <a href="docs/images/showcase/export-queue.webp"><img src="docs/images/showcase/export-queue.webp" width="36%" align="top" alt="내보내기 대기열" /></a>
</p>

### 테두리 없이

<p align="center">
  <a href="docs/images/showcase/unframed-sunset.webp"><img src="docs/images/showcase/unframed-sunset.webp" width="31%" align="top" alt="차창 밖 노을" /></a>
  <a href="docs/images/showcase/unframed-city.webp"><img src="docs/images/showcase/unframed-city.webp" width="31%" align="top" alt="해 질 녘 도심 거리" /></a>
  <a href="docs/images/showcase/unframed-station.webp"><img src="docs/images/showcase/unframed-station.webp" width="31%" align="top" alt="역 안의 빛과 그림자" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-blossoms.webp"><img src="docs/images/showcase/unframed-blossoms.webp" width="31%" align="top" alt="햇살을 받은 꽃" /></a>
  <a href="docs/images/showcase/unframed-sign.webp"><img src="docs/images/showcase/unframed-sign.webp" width="31%" align="top" alt="나무 그늘 아래 표지판" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-escalator.webp"><img src="docs/images/showcase/unframed-escalator.webp" width="64%" align="top" alt="조명 아래 에스컬레이터" /></a>
</p>

### 필름 테두리 적용

<p align="center">
  <a href="docs/images/showcase/framed-scooters.webp"><img src="docs/images/showcase/framed-scooters.webp" width="31%" align="top" alt="길가에 세워 둔 스쿠터" /></a>
  <a href="docs/images/showcase/framed-interior.webp"><img src="docs/images/showcase/framed-interior.webp" width="31%" align="top" alt="실내에 드리운 빛과 그림자" /></a>
  <a href="docs/images/showcase/framed-garden.webp"><img src="docs/images/showcase/framed-garden.webp" width="31%" align="top" alt="나무 아래 정원" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/framed-dog.webp"><img src="docs/images/showcase/framed-dog.webp" width="31%" align="top" alt="강아지" /></a>
  <a href="docs/images/showcase/framed-cat.webp"><img src="docs/images/showcase/framed-cat.webp" width="31%" align="top" alt="고양이" /></a>
</p>

<sub>사진을 누르면 크게 볼 수 있습니다. 구도와 색은 그대로 두고 웹용으로 크기를 줄인 뒤 메타데이터를 삭제했습니다.</sub>

## 백업과 개인정보 보호

- ‘설정’의 ‘앱 백업’에서 설정, 레시피, 내보내기 기록과 사진 링크를 ZIP으로 저장할 수 있습니다. ZIP은 암호화되지 않으며 **사진 파일은 들어 있지 않습니다**. 휴대폰을 바꿀 때는 원본과 편집한 사진을 따로 옮기세요. 복원 후 사진 접근 권한이 다시 필요할 수 있습니다.
- 사진 편집과 내보내기는 기기에서 처리합니다. 앱을 열 때 주기적으로 인터넷에 연결해 업데이트를 확인합니다. 설정에서 직접 확인할 수도 있습니다. 카메라 권한은 레시피 QR 코드를 스캔할 때 씁니다.
- 문제가 생기면 [Issues](https://github.com/rasang/filmroom/issues)에 앱 버전과 기기명, 문제를 재현하는 순서를 알려 주세요. ‘진단 로그’에서 개인정보를 가린 텍스트 파일을 공유할 수 있습니다.

## 개발과 라이선스

안드로이드 화면은 Kotlin으로 작성했고, JNI를 통해 Rust 이미지 처리 엔진을 호출합니다. 직접 빌드하려면 [빌드 방법](docs/DEVELOPMENT.md)에 따라 네이티브 라이브러리와 서명을 준비하세요. 일부 [효과음](docs/EFFECT_AUDIO_SETUP.md)은 별도로 준비해야 합니다.

필름과 인화지 시뮬레이션은 Andrea Volpato의 [spektrafilm](https://github.com/andreavolpato/spektrafilm)과 Rust 이식판 [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs)를 기반으로 합니다. 필름 데이터 96종은 Hanze Qiu와 기여자들이 만든 [SpektraLab](https://github.com/JamesQiu2005/SpektraLab)에서 가져왔습니다. [데이터 출처](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt)

코드에는 [GPL-3.0](LICENSE), 관련 [필름 데이터와 LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt)에는 CC BY-SA 4.0을 적용합니다. [기타 라이선스](app/src/main/assets/licenses) · [Material Symbols 고지](third-party/material-symbols-reset-settings/NOTICE.txt)

[필름 일러스트](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)는 프로젝트에서 직접 제작했고 [필름 테두리](docs/FILM_STOCK_ARTWORK.md)는 실물 자료를 참고해 그렸습니다. 상표권은 각 소유자에게 있습니다. 제품명은 식별용이며 해당 브랜드와의 제휴나 보증을 뜻하지 않습니다.

This product includes DNG technology under license by Adobe.
