<div align="center">

# Filmroom

**안드로이드에서 쓰는 필름 암실**

필름 123종 · 인화지 7종 · 영화용 프린트 필름 3종

사진은 휴대폰에서 처리합니다. 회원 가입이 필요 없고 광고도 없습니다.

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md) · **한국어**

[APK 다운로드](https://github.com/rasang/filmroom/releases/latest) · [최근 업데이트](#설치와-업데이트) · [사용법](#첫-사진-편집하기) · [화면과 예시 사진](#화면과-예시-사진) · [지원 형식](#지원-형식) · [빌드 방법](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## 설치와 업데이트

[정식 버전 0.1.23](https://github.com/rasang/filmroom/releases/tag/v0.1.23)은 안드로이드 10 이상을 사용하는 64비트 ARM 기기에서 실행됩니다. 설정에서 한국어, 중국어 간체, 영어, 일본어 중 하나를 선택할 수 있습니다.

| 버전 | 주요 변경 사항 |
| --- | --- |
| [0.1.23](docs/releases/0.1.23.md) | 필름 96종을 추가했습니다. 전체 화면에서 필름을 고르고 테두리의 각인, 프레임 번호, 날짜를 편집할 수 있습니다. Ultra HDR JPEG로 저장하거나 Live Photo와 동영상의 출력 크기를 선택할 수 있습니다. |
| [0.1.22.2](docs/releases/0.1.22.2.md) | DNG 파일을 Adobe DNG SDK로 읽습니다. RAW 사진의 비네팅과 색수차를 보정하고, 편집 화면에서 Live Photo를 미리 보거나 내보낼 수 있습니다. |
| [0.1.22.1](docs/RELEASE_0_1_22_1.md) | Vulkan으로 사진을 더 빠르게 내보낼 수 있는 기기가 늘었습니다. 큰 사진에 할레이션 효과를 적용할 때 메모리를 덜 씁니다. |
| [0.1.22](docs/RELEASE_0_1_22.md) | 일부 vivo 기기에서 사진과 동영상을 따로 저장한 Live Photo를 불러올 수 있습니다. 효과 미리보기의 크기와 여백이 잘못 표시되던 문제를 고쳤습니다. |

0.1.17부터는 서명이 같으면 기존 앱을 지우지 않고 업데이트할 수 있습니다. 0.1.16 이하 버전은 [기존 앱을 먼저 삭제](docs/RELEASE_0_1_17.md)해 주세요. 앱을 삭제하면 편집 설정과 임시 사진, 내보내기 대기열이 사라집니다. 갤러리나 다운로드 폴더에 저장한 사진은 그대로 남습니다.

### 개발 버전

아래 변경 사항은 0.1.23 출시 이후 [`dev`](https://github.com/rasang/filmroom/tree/dev) 브랜치에 추가했습니다.

- 필름 목록을 펼치면 편집 중인 사진으로 **필름별 색감을 비교**할 수 있습니다. 필름을 누르면 입자와 빛 번짐, 할레이션까지 적용한 결과를 볼 수 있습니다.
- 목록을 접거나 펼친 상태에서 **필름을 길게 누르면** 상세 카드가 열립니다. 인화지와 영화용 프린트 필름, ‘없음’에도 카드가 있습니다. 좌우로 넘겨보다가 카드 밖을 누르거나 뒤로 가면 원래 선택이 유지됩니다. 필름을 바꾸려면 ‘필름 선택’을 누르세요.
- 사진을 불러오면 작은 이미지를 먼저 보여 주고, 메모리에 여유가 있으면 **미리보기 해상도를 높입니다**. 큰 사진을 처리할 때는 GPU가 앞서 계산한 결과를 재사용합니다.

<p align="center">
  <a href="docs/images/showcase/film-story-ko.webp"><img src="docs/images/showcase/film-story-ko.webp" width="34%" align="top" alt="Kodak Gold 200 상세 카드" /></a>
  <a href="docs/images/showcase/paper-story-ko.webp"><img src="docs/images/showcase/paper-story-ko.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II 상세 카드" /></a>
</p>

<sub>[필름](docs/film-story-artwork.md)과 [인화지](docs/print-stories.md) 상세 카드입니다. 이미지를 누르면 크게 볼 수 있습니다.</sub>

개발 버전에서는 예전 필름 테두리 이미지를 삭제했습니다. 내보내기 대기열에서 기존 테두리를 쓸 수 없다는 안내가 뜨면 원본을 다시 열고 새 테두리를 골라 내보내세요.

## 첫 사진 편집하기

1. ‘가져오기’를 눌러 사진을 고르세요. RAW 파일은 ‘파일에서 사진/RAW 선택’으로 불러옵니다.
2. 필름 목록을 위로 밀고 종류나 브랜드별로 살펴보세요. 원하는 필름을 누르거나, 필름 효과 없이 편집하려면 ‘없음’을 고르세요.
3. 노출과 입자, 할레이션을 조절한 뒤 ‘원본과 비교’를 눌러 차이를 확인하세요. 사진을 자르거나 수평을 맞출 때는 ‘구도’를 엽니다.
4. ‘내보내기’에서 형식과 크기, 색 공간을 선택하세요. 원본은 그대로 두고 새 파일로 저장합니다. 작업이 중단되면 내보내기 대기열에서 이어서 진행할 수 있습니다.

**네거티브 필름을 고르면 왜 색이 반대로 보이나요?** ‘직접 스캔’은 네거티브 필름에 맺힌 색을 그대로 보여 줍니다. ‘인화’로 바꾸고 인화지나 영화용 프린트 필름을 고르면 인화한 사진처럼 보입니다. 리버설 필름은 ‘직접 스캔’만 지원합니다.

### 구도와 필름 테두리

‘구도’에서 판형을 선택하세요. ‘필름 테두리’에서 미리보기를 누르면 테두리 모양을 바꿀 수 있습니다. 각인과 프레임 번호, 날짜도 편집할 수 있습니다. 같은 사진에서 135와 120을 오갈 때는 각각 마지막으로 선택한 판형을 기억합니다.

| 필름 규격 | 판형 | 테두리 |
| --- | --- | --- |
| 135 | 표준, 하프, XPan | 6종 |
| 120 | 645, 6×6, 6×7, 6×9, 6×17 | 4종 |

### RAW 렌즈 보정

‘조정’ 맨 아래에 있는 ‘프로파일 보정’은 기본으로 켜져 있습니다. 사진에 기록된 렌즈 정보를 먼저 쓰고, 일부 기종에서는 부족한 정보를 앱에 내장된 Lensfun 데이터로 보완합니다. ‘사진 정보’에서 왜곡, 비네팅, 색수차 중 어떤 보정이 적용됐는지 확인할 수 있습니다.

## 레시피와 사진 효과

‘레시피’에서 편집 설정을 저장하세요. 저장한 레시피를 길게 누르면 QR 코드로 공유할 수 있습니다. 받은 코드는 카메라로 스캔하거나 갤러리에서 골라 저장한 뒤 ‘적용’을 누르세요. 레시피에는 사진을 제외한 편집 설정이 담깁니다. 다른 사진에 쓸 때는 자르기 영역과 직접 입력한 날짜를 확인하세요. [레시피 안내](docs/SAVED_PRESETS.md) · [QR 코드 공유](docs/PRESET_QR_SHARING.md)

### 라이트 테이블과 뷰파인더

편집 화면 상단에서 Live Photo를 열고 ‘라이트 테이블’이나 ‘뷰파인더’를 고르세요. 사진을 길게 누르면 효과가 다시 재생됩니다. ‘내보내기’를 누르면 Live Photo로 저장됩니다. 일반 사진으로 저장하려면 효과를 ‘없음’으로 바꾸세요.

| 라이트 테이블 | 뷰파인더 |
| --- | --- |
| [![라이트 테이블](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![뷰파인더](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>위 미리보기에는 소리가 없습니다. 누르면 MP4가 열립니다. [예시 영상 제작 방법](docs/assets/effects/README.md)</sub>

내보내기 기록에서도 효과를 열어 MP4나 Live Photo로 저장할 수 있습니다. 내보내기 화면에 크기별 예상 해상도가 표시됩니다. 기기와 갤러리 앱에 따라 [Live Photo 지원 여부](docs/LIVE_PHOTO_DEVICE_ADMISSION.md)가 달라 다른 기기로 보낼 때는 MP4가 편합니다.

## 지원 형식

| 가져오기 | 지원 범위 |
| --- | --- |
| JPEG, PNG | PNG의 투명한 부분은 흰색으로 채웁니다. |
| [HEIC](docs/HEIC_IMPORT.md) | 기기에서 디코딩할 수 있는 일부 8비트 HEVC 정지 이미지. P3는 sRGB로 변환합니다. |
| [DNG](third-party/adobe-dng-sdk/README.md) | Adobe DNG SDK 1.7.1로 모자이크, 선형, 흑백 DNG를 읽습니다. JPEG XL로 압축한 DNG도 지원합니다. |
| [카메라 RAW](codecs/README.md) | NEF, CR2, CR3, ARW, ORF, ORI, PEF, [RAF](docs/FUJIFILM_RAF.md), RW2. 카메라 기종과 촬영 방식에 따라 지원 범위가 다릅니다. |
| 모션 포토 | 동영상이 포함된 일부 JPEG와 사진·동영상이 한 쌍으로 저장된 일부 vivo 파일. 동영상 파일을 따로 읽을 때는 접근 권한을 요청할 수 있습니다. |

RAW(DNG 포함)와 HEIC는 최대 5,200만 화소까지 불러올 수 있습니다. CR3는 단일 촬영한 RAW와 C-RAW 중 일부를 지원합니다. 픽셀 시프트로 합성한 PEF는 지원하지 않습니다. 큰 사진을 처리하려면 메모리와 임시 저장 공간에 여유가 있어야 합니다.

| 내보내기 | 용도 |
| --- | --- |
| JPEG | 일상적인 사진 공유에 적합합니다. 품질은 1~100 사이에서 고를 수 있고 기본값은 95입니다. |
| Ultra HDR JPEG | HDR을 지원하는 화면과 앱에서는 밝은 부분의 디테일이 더 잘 보입니다. 그 외에는 일반 JPEG로 표시됩니다. |
| 8비트 PNG | 사진을 다시 편집하거나 지면에 배치할 때 무손실로 저장할 수 있습니다. |
| 16비트 TIFF | 색을 더 세밀하게 보정할 때 유용합니다. 파일 크기가 큽니다. |
| MP4, Live Photo | 라이트 테이블이나 뷰파인더 효과를 저장합니다. |

JPEG와 PNG는 갤러리의 ‘暗房’ 앨범에, TIFF는 ‘다운로드/暗房’에 저장됩니다. SDR 사진의 색 공간은 sRGB, Display P3, Adobe RGB (1998) 중에서 선택할 수 있습니다. 내보낸 사진에 원본의 **GPS 좌표와 촬영자 정보**가 남을 수 있으니 공개하기 전에 [메타데이터](docs/EXPORT_METADATA.md)를 확인하세요.

## 화면과 예시 사진

사용자가 보내 준 화면과 사진입니다. 이전 버전에서 찍은 화면이라 지금과 메뉴나 테두리 모양이 조금 다릅니다.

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
- 사진 편집과 내보내기는 기기에서 처리합니다. 일정 시간이 지나면 다음에 앱을 열 때 인터넷에 연결해 업데이트를 확인합니다. 설정에서 직접 확인할 수도 있습니다. 카메라 권한은 레시피 QR 코드를 스캔할 때 씁니다.
- 문제가 생기면 [Issues](https://github.com/rasang/filmroom/issues)에 앱 버전과 기기명, 문제를 재현하는 순서를 알려 주세요. ‘진단 로그’에서 개인정보를 가린 텍스트 파일을 공유할 수 있습니다.

## 개발과 라이선스

안드로이드 화면은 Kotlin으로 작성했고, JNI를 통해 Rust 이미지 처리 엔진을 호출합니다. 직접 빌드하려면 [빌드 방법](docs/DEVELOPMENT.md)에 따라 네이티브 라이브러리와 서명을 준비하세요. 일부 [효과음](docs/EFFECT_AUDIO_SETUP.md)은 별도로 준비해야 합니다.

필름과 인화지 시뮬레이션은 Andrea Volpato의 [spektrafilm](https://github.com/andreavolpato/spektrafilm)과 Rust 이식판 [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs)를 기반으로 합니다. 0.1.23에서 추가한 필름 데이터 96종은 Hanze Qiu와 기여자들이 만든 [SpektraLab](https://github.com/JamesQiu2005/SpektraLab)에서 가져왔습니다. [데이터 출처](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt)

코드에는 [GPL-3.0](LICENSE), 관련 [필름 데이터와 LUT](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt)에는 CC BY-SA 4.0을 적용합니다. [기타 라이선스](app/src/main/assets/licenses) · [Material Symbols 고지](third-party/material-symbols-reset-settings/NOTICE.txt)

[필름 일러스트](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md)는 프로젝트에서 직접 제작했고 [필름 테두리](docs/FILM_STOCK_ARTWORK.md)는 실물 자료를 참고해 그렸습니다. 상표권은 각 소유자에게 있습니다. 제품명은 식별용이며 해당 브랜드와의 제휴나 보증을 뜻하지 않습니다.

This product includes DNG technology under license by Adobe.
