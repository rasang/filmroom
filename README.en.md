<div align="center">

# Filmroom

**A darkroom for Android**

123 film simulations · 7 photographic papers · 3 motion picture print films

Edit photos on your phone, even offline. No account required. No ads.

[简体中文](README.md) · **English** · [日本語](README.ja.md) · [한국어](README.ko.md)

[Download APK](https://github.com/rasang/filmroom/releases/latest) · [Release notes](https://github.com/rasang/filmroom/releases) · [Get started](#your-first-photo) · [Screenshots & samples](#screenshots--samples) · [Formats](#supported-formats) · [Build guide](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## Installation

Filmroom runs on 64-bit ARM devices with Android 10 or later.

On first launch, Filmroom suggests English, Simplified Chinese, Japanese or Korean based on your phone’s language. If there’s no match, it suggests English. Tap **Continue** to confirm your choice. You can change it later in **Settings**.

<details>
<summary>Updating an existing installation</summary>

If you have 0.1.17 or later, install the APK over your existing copy as long as the signatures match. For 0.1.16 or earlier, [uninstall the old version first](docs/RELEASE_0_1_17.md). This clears edit settings, temporary photos and queued exports. Photos in your gallery or Downloads stay where they are.

</details>

## Your first photo

1. Tap **Import** and pick a photo from your gallery. For RAW files, tap **Choose a photo/RAW from files**.
2. Swipe up on the film strip to compare colors across films using your own photo. Tap a film to see the grain, diffusion and halation.
3. Raise **Brightness** if the photo looks dark, or lower **Grain strength** for a smoother image. Tap **Compare with original** in the lower right to check your edits.
4. Tap **Export** and choose a format, size and color space. Filmroom keeps your original intact. If an export stops, resume it from the **Export queue**.

### Film and paper

Filter films by type or brand. If the colors look too strong, turn on **Group by style** and try a film under **Soft color**.

Press and hold a film to check its speed, see how it’s developed and read its story. Swipe to browse other films without changing your selection. Tap **Use film** to switch. You can also press and hold a paper or print film to learn more about it.

<p align="center">
  <a href="docs/images/showcase/film-story-en.webp"><img src="docs/images/showcase/film-story-en.webp" width="34%" align="top" alt="Kodak Gold 200 story card" /></a>
  <a href="docs/images/showcase/paper-story-en.webp"><img src="docs/images/showcase/paper-story-en.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II story card" /></a>
</p>

<sub>[Film artwork](docs/film-story-artwork.md) · [Paper and print film references](docs/print-stories.md)</sub>

**Why do the colors look inverted?** **Direct scan** preserves the inverted colors of a negative. Set **Imaging method** to **Print** to see how the photo would look on paper. Slide film uses **Direct scan** only and gives you a positive image.

### Cropping and borders

Open **Composition** to crop, straighten or choose a frame size. In **Border**, tap the preview to pick a style, then edit the lettering, frame number and date. Filmroom remembers the 135 and 120 frame sizes separately for each photo.

| Film format | Frame sizes | Border styles |
| --- | --- | --- |
| 135 | Full frame, half frame, XPan | 6 |
| 120 | 645, 6×6, 6×7, 6×9, 6×17 | 4 |

**Just want a border?** Set both film and paper to **None**. If you don’t see **None** in the film list, select **All** and **All brands**. When films are grouped by style, look for **No film**.

If the export queue says a border is no longer available, reopen the original photo, choose another border and export again.

### RAW lens corrections

At the bottom of **Adjustments**, you’ll find **Profile corrections** turned on by default. Filmroom reads lens data from the photo and, for some cameras, fills in missing values from Lensfun. Open **Photo information** to see which corrections Filmroom applied for distortion, vignetting and color fringing.

## Saving and sharing recipes

Save your settings under **Recipes**. Press and hold a saved recipe to share it as a QR code. To use a recipe someone sent you, scan the code or open the QR image from your gallery, save the recipe and tap **Apply**.

Recipes contain settings only. Check the crop and any date you entered when you apply a recipe to another photo. [Recipe guide](docs/SAVED_PRESETS.md) · [QR sharing](docs/PRESET_QR_SHARING.md)

## Light table and viewfinder

Open **Live Photo** at the top of the editor and choose **Light table** or **Viewfinder**. Press and hold the photo to replay the effect. Tap **Export** to save a Live Photo. For a still image, set the effect to **None**.

| Light table | Viewfinder |
| --- | --- |
| [![Light table](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![Viewfinder](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>Tap either silent preview to play the MP4. [How the demos were made](docs/assets/effects/README.md)</sub>

You can also open an effect from your export history, choose a size and save it as an MP4 or a Live Photo. [Live Photo support](docs/LIVE_PHOTO_DEVICE_ADMISSION.md) varies by phone and gallery app. MP4 works well for sharing across devices.

## Supported formats

| Import | Details |
| --- | --- |
| JPEG, PNG | Transparent areas in PNGs appear on a white background. |
| [HEIC](docs/HEIC_IMPORT.md) | Selected 8-bit HEVC stills on devices with a compatible decoder. P3 images are converted to sRGB. |
| [DNG](third-party/adobe-dng-sdk/README.md) | Mosaic, linear and monochrome DNGs, including files compressed with JPEG XL. |
| [Camera RAW](codecs/README.md) | NEF, CR2, CR3, ARW, ORF, ORI, PEF, [RAF](docs/FUJIFILM_RAF.md) and RW2. Support varies by camera and shooting mode. |
| Motion photos | Some JPEGs with embedded video and photos that certain vivo phones save as separate image and video files. Android may ask for access to the video. |

RAW files (including DNG) and HEIC images have a 52 MP import limit. CR3 support covers some single-shot RAW and C-RAW files. Pixel Shift PEF files are unsupported. Large images need extra memory and temporary storage.

| Export | When to use it |
| --- | --- |
| JPEG | Everyday sharing. Quality ranges from 1 to 100 and defaults to 95. |
| Ultra HDR JPEG | Show extra highlight detail on HDR displays with compatible viewers. Other viewers display the standard JPEG. |
| 8-bit PNG | Save a lossless copy for layout or further editing. |
| 16-bit TIFF | Keep more precision for color grading. Expect larger files. |
| MP4, Live Photo | Save a Light table or Viewfinder effect. |

JPEGs and PNGs appear in the **暗房** album. TIFFs go to **Downloads/暗房**. For SDR photos, choose sRGB, Display P3 or Adobe RGB (1998).

Exports can retain **GPS coordinates and author details** from the original. Check the [metadata](docs/EXPORT_METADATA.md) before posting publicly.

## Screenshots & samples

Filmroom users shared these photos and screenshots. Some show earlier versions of the editor and borders.

### Editor and export queue

<p align="center">
  <a href="docs/images/showcase/editor.webp"><img src="docs/images/showcase/editor.webp" width="36%" align="top" alt="Photo editor" /></a>
  <a href="docs/images/showcase/export-queue.webp"><img src="docs/images/showcase/export-queue.webp" width="36%" align="top" alt="Background export queue" /></a>
</p>

### Without borders

<p align="center">
  <a href="docs/images/showcase/unframed-sunset.webp"><img src="docs/images/showcase/unframed-sunset.webp" width="31%" align="top" alt="Sunset through a window" /></a>
  <a href="docs/images/showcase/unframed-city.webp"><img src="docs/images/showcase/unframed-city.webp" width="31%" align="top" alt="City road at dusk" /></a>
  <a href="docs/images/showcase/unframed-station.webp"><img src="docs/images/showcase/unframed-station.webp" width="31%" align="top" alt="Light and shadow at a station" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-blossoms.webp"><img src="docs/images/showcase/unframed-blossoms.webp" width="31%" align="top" alt="Sunlit blossoms" /></a>
  <a href="docs/images/showcase/unframed-sign.webp"><img src="docs/images/showcase/unframed-sign.webp" width="31%" align="top" alt="A sign in the shade" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/unframed-escalator.webp"><img src="docs/images/showcase/unframed-escalator.webp" width="64%" align="top" alt="An escalator under ceiling lights" /></a>
</p>

### With borders

<p align="center">
  <a href="docs/images/showcase/framed-scooters.webp"><img src="docs/images/showcase/framed-scooters.webp" width="31%" align="top" alt="Parked scooters" /></a>
  <a href="docs/images/showcase/framed-interior.webp"><img src="docs/images/showcase/framed-interior.webp" width="31%" align="top" alt="Light in a room" /></a>
  <a href="docs/images/showcase/framed-garden.webp"><img src="docs/images/showcase/framed-garden.webp" width="31%" align="top" alt="Garden under the trees" /></a>
</p>
<p align="center">
  <a href="docs/images/showcase/framed-dog.webp"><img src="docs/images/showcase/framed-dog.webp" width="31%" align="top" alt="A dog" /></a>
  <a href="docs/images/showcase/framed-cat.webp"><img src="docs/images/showcase/framed-cat.webp" width="31%" align="top" alt="A cat" /></a>
</p>

<sub>Tap a photo to enlarge it. We resized the photos and removed metadata, keeping the original framing and colors.</sub>

## Backup and privacy

- Open **App backup** in **Settings** to export a ZIP with your settings, recipes, export history and links to photos. The ZIP is unencrypted and **contains no image files**. Transfer your originals and exports separately. You may need to grant photo access again after restoring a backup.
- Filmroom edits and exports photos on your device. It occasionally checks for updates at startup. You can also check manually in **Settings**. Camera access lets you scan recipe codes.
- To [report a problem](https://github.com/rasang/filmroom/issues), include your app version, phone model and steps to reproduce it. You can attach a redacted text file from **Diagnostic logs**.

## Development and licensing

The Android app uses Kotlin and calls a Rust image engine through JNI. Follow the [build guide](docs/DEVELOPMENT.md) to prepare the native libraries and sign your build. Some [sound recordings](docs/EFFECT_AUDIO_SETUP.md) require separate setup.

Filmroom builds on Andrea Volpato’s [spektrafilm](https://github.com/andreavolpato/spektrafilm) and its Rust port, [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs). The data for [96 film profiles](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt) comes from [SpektraLab](https://github.com/JamesQiu2005/SpektraLab) by Hanze Qiu and contributors.

The code is licensed under [GPL-3.0](LICENSE). The relevant [film profiles and LUTs](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) use CC BY-SA 4.0. See [third-party notices](app/src/main/assets/licenses) and the [Material Symbols notice](third-party/material-symbols-reset-settings/NOTICE.txt).

The Filmroom team created the [film illustrations](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md) and drew the [borders](docs/FILM_STOCK_ARTWORK.md) from physical references. Trademarks belong to their respective owners. Product names identify the films and papers and imply no endorsement.

This product includes DNG technology under license by Adobe.
