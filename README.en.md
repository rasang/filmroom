<div align="center">

# Filmroom

**A darkroom for Android**

123 film simulations · 7 photographic papers · 3 motion picture print films

Edit offline on your phone. No account or ads.

[简体中文](README.md) · **English** · [日本語](README.ja.md) · [한국어](README.ko.md)

[Download APK](https://github.com/rasang/filmroom/releases/latest) · [Recent releases](#installation-and-releases) · [Get started](#your-first-photo) · [Screenshots & samples](#screenshots--samples) · [Formats](#supported-formats) · [Build guide](docs/DEVELOPMENT.md)

<img src="app/src/main/assets/film-rolls/kodak_portra_400.webp" width="100" alt="Portra 400" />
<img src="app/src/main/assets/film-rolls/fujifilm_c200.webp" width="100" alt="Fujifilm C200" />
<img src="app/src/main/assets/film-rolls/kodak_gold_200.webp" width="100" alt="Kodak Gold 200" />
<img src="app/src/main/assets/film-rolls/fujifilm_provia_100f.webp" width="100" alt="Provia 100F" />
<img src="app/src/main/assets/film-rolls/kodak_vision3_500t.webp" width="100" alt="Vision3 500T" />
<img src="app/src/main/assets/film-rolls/kodak_ektar_100.webp" width="100" alt="Ektar 100" />

</div>

## Installation and releases

[Filmroom 0.1.23](https://github.com/rasang/filmroom/releases/tag/v0.1.23) runs on 64-bit ARM devices with Android 10 or later. Choose English, Simplified Chinese, Japanese or Korean in Settings.

| Release | Highlights |
| --- | --- |
| [0.1.23](docs/releases/0.1.23.md) | Browse 96 new film simulations in a full-screen picker. Customize border lettering, frame numbers and dates. Export Ultra HDR JPEGs and choose the size of your Live Photos and videos. |
| [0.1.22.2](docs/releases/0.1.22.2.md) | The Adobe DNG SDK handles DNG files. RAW lens corrections now cover vignetting and color fringing. Preview and export Live Photos from the editor. |
| [0.1.22.1](docs/RELEASE_0_1_22_1.md) | More phones can use Vulkan for GPU exports. Rendering halation on large photos takes less memory. |
| [0.1.22](docs/RELEASE_0_1_22.md) | Import Live Photos that some vivo phones store as separate image and video files. Fixed scaling and unwanted margins in effect previews. |

You can update in place from 0.1.17 or later if both builds use the same signing certificate. If you have 0.1.16 or earlier, [uninstall it first](docs/RELEASE_0_1_17.md). Uninstalling clears edit settings, temporary photos and queued exports. Photos already saved to your gallery or Downloads stay there.

### On the dev branch

These features landed on [`dev`](https://github.com/rasang/filmroom/tree/dev) after 0.1.23 shipped.

- **Compare colors before you pick a film.** Expand the picker to see your photo on each thumbnail. Tap a stock to see the full effect, including grain, diffusion and halation.
- **Read the story behind a film or paper.** Press and hold a film in the strip or grid. You can also open cards for papers, print films and **None**. Swipe between cards. Tap outside the card or press Back to keep your current selection. Tap **Use film** to switch.
- **Progressive previews.** Filmroom shows a small preview first, then loads a sharper one as memory allows. The GPU reuses calculations when rendering large photos.

<p align="center">
  <a href="docs/images/showcase/film-story-en.webp"><img src="docs/images/showcase/film-story-en.webp" width="34%" align="top" alt="Kodak Gold 200 story card" /></a>
  <a href="docs/images/showcase/paper-story-en.webp"><img src="docs/images/showcase/paper-story-en.webp" width="34%" align="top" alt="Fujifilm Crystal Archive Type II story card" /></a>
</p>

<sub>Tap a [film](docs/film-story-artwork.md) or [paper](docs/print-stories.md) card above to see it at full size.</sub>

This branch removes the artwork for retired borders. If a queued export reports an unavailable border, reopen the original photo, choose a new border and export again.

## Your first photo

1. Pick a photo from your gallery or file manager. For RAW files, tap **Choose a photo/RAW from files**.
2. Swipe up on the film strip to browse by type or brand. Tap a film to try it, or choose **None** to edit without a film simulation.
3. Adjust exposure, grain and halation. Compare the result with the original. Open **Composition** to crop or straighten the photo.
4. Tap **Export** and choose a format, size and color space. Filmroom saves a new file and keeps your original. You can resume interrupted jobs from the export queue.

**Why are the colors inverted?** A **Direct scan** shows the negative as it is. Choose **Print** and pick a paper or print film to get a positive image. Slide film uses **Direct scan** only.

### Cropping and borders

Choose a frame size under **Composition**. In **Border**, tap the preview to pick a style, then edit the lettering, frame number and date. When you switch between 135 and 120 on the same photo, Filmroom remembers the last frame size you chose for each.

| Film format | Frame sizes | Border styles |
| --- | --- | --- |
| 135 | Full frame, half frame, XPan | 6 |
| 120 | 645, 6×6, 6×7, 6×9, 6×17 | 4 |

### RAW lens corrections

You’ll find **Profile corrections** at the bottom of **Adjustments**. It’s on by default. Filmroom uses lens data from the photo first. For some cameras, it can fill in missing values from its built-in Lensfun database. Open **Photo information** to see which corrections were applied for distortion, vignetting and color fringing.

## Recipes and photo effects

Save your edits under **Recipes**. Press and hold a saved recipe to share it as a QR code. To import one, scan the code or pick it from your gallery, save the recipe and tap **Apply**. Recipes contain settings only. Check the crop and any custom date when you apply one to another photo. [Recipe guide](docs/SAVED_PRESETS.md) · [QR sharing](docs/PRESET_QR_SHARING.md)

### Light table and viewfinder

Open **Live Photo** at the top of the editor. Choose **Light table** or **Viewfinder**, then press and hold the photo to replay the effect. Tap **Export** to save a Live Photo. To save a still, set the effect to **None**.

| Light table | Viewfinder |
| --- | --- |
| [![Light table](docs/assets/effects/light-table.gif)](docs/assets/effects/light-table.mp4) | [![Viewfinder](docs/assets/effects/viewfinder.gif)](docs/assets/effects/viewfinder.mp4) |

<sub>Click either silent preview to open the MP4. [How the demos were made](docs/assets/effects/README.md)</sub>

You can also open a photo in your export history and save the effect as an MP4 or Live Photo. The export dialog estimates the dimensions for each size. [Live Photo support](docs/LIVE_PHOTO_DEVICE_ADMISSION.md) varies by phone and gallery app. For sharing across devices, use MP4.

## Supported formats

| Import | Details |
| --- | --- |
| JPEG, PNG | Transparent areas in PNGs appear on a white background. |
| [HEIC](docs/HEIC_IMPORT.md) | Selected 8-bit HEVC stills on devices with a compatible decoder. P3 images are converted to sRGB. |
| [DNG](third-party/adobe-dng-sdk/README.md) | Adobe DNG SDK 1.7.1 handles mosaic, linear and monochrome DNGs, including files compressed with JPEG XL. |
| [Camera RAW](codecs/README.md) | NEF, CR2, CR3, ARW, ORF, ORI, PEF, [RAF](docs/FUJIFILM_RAF.md) and RW2. Support varies by camera and shooting mode. |
| Motion photos | Compatible JPEGs with embedded video and some vivo image/video pairs. Android may ask for video access if the clip is stored separately. |

RAW files (including DNG) and HEIC images have a 52 MP import limit. CR3 support covers some single-shot RAW and C-RAW files. Pixel Shift PEF files are unsupported. Large images need extra memory and temporary storage.

| Export | When to use it |
| --- | --- |
| JPEG | Everyday sharing. Quality ranges from 1 to 100 and defaults to 95. |
| Ultra HDR JPEG | Show extra highlight detail on HDR displays with compatible viewers. Other viewers display the standard JPEG. |
| 8-bit PNG | Save a lossless copy for layout or further editing. |
| 16-bit TIFF | Keep more precision for color grading. Expect larger files. |
| MP4, Live Photo | Save a Light table or Viewfinder effect. |

JPEGs and PNGs appear in the **暗房** album. TIFFs go to **Downloads/暗房**. For SDR photos, choose sRGB, Display P3 or Adobe RGB (1998). Exports can retain **GPS coordinates and author details** from the original. Check the [metadata](docs/EXPORT_METADATA.md) before posting publicly.

## Screenshots & samples

These screenshots and photos came from users. The interface and borders shown here are from earlier versions.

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

<sub>Click a photo to enlarge it. Web copies keep the full composition and original grading. They have been resized and stripped of metadata.</sub>

## Backup and privacy

- In **Settings**, open **App backup** to export a ZIP with settings, recipes, export history and links to photos. The ZIP is unencrypted and **contains no image files**. Transfer your originals and exports separately. You may need to grant access again after restoring a backup.
- Editing and export run on your device. Filmroom occasionally checks for updates at startup. You can also check manually in Settings. Camera access is for scanning recipe codes.
- To [report a problem](https://github.com/rasang/filmroom/issues), include your app version, phone model and steps to reproduce it. You can attach a redacted text file from **Diagnostic logs**.

## Development and licensing

The Android app uses Kotlin and calls a Rust image engine through JNI. Follow the [build guide](docs/DEVELOPMENT.md) to prepare the native libraries and sign your build. Some [sound recordings](docs/EFFECT_AUDIO_SETUP.md) require separate setup.

Filmroom builds on Andrea Volpato’s [spektrafilm](https://github.com/andreavolpato/spektrafilm) and the [spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs) Rust port. The 96 profiles added in 0.1.23 come from [SpektraLab](https://github.com/JamesQiu2005/SpektraLab) by Hanze Qiu and contributors. See the [profile credits](app/src/main/assets/licenses/spektralab/EXPANSION-ATTRIBUTION.txt).

The code is licensed under [GPL-3.0](LICENSE). The relevant [film profiles and LUTs](app/src/main/assets/licenses/SPEKTRAFILM_LICENSE.txt) use CC BY-SA 4.0. See [third-party notices](app/src/main/assets/licenses) and the [Material Symbols notice](third-party/material-symbols-reset-settings/NOTICE.txt).

The project created the [film illustrations](app/src/main/assets/film-rolls/ASSET_PROVENANCE.md) and drew the [borders](docs/FILM_STOCK_ARTWORK.md) from references. Trademarks belong to their respective owners. Product names identify the films and papers and imply no endorsement.

This product includes DNG technology under license by Adobe.
