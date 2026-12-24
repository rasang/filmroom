# Print medium stories

The ten print profiles use their own numbers and follow the order of the attached print controls. The unnumbered choice has the cover number 000. A story lookup uses both the deck and the engine ID because each deck has a different `none` story. Applying a print choice calls the ordinary paper button.

The primary documents and their URLs are in `app/src/main/assets/print-stories/catalog.json`. Each translation supplies the title, vignette and short feature. The vignettes are original scenes. The source page describes the physical material. Paper finish, filter grade and development chemistry are historical context, with no new rendering controls.

## Editorial cross-checks

| Stock | Detail to check | Additional reference |
| --- | --- | --- |
| Crystal Archive Type II | Type II, variations in green, RA-4 compatibility | [Type II paper](https://www.adorama.com/fjp8610g.html) and [processing](https://www.bhphotovideo.com/c/product/152416-REG/Fujifilm_600002077_Fujicolor_Crystal_Archive_Paper.html) |
| VISION 2383 | Projection print, black density and neutral highlights | [Kodak VISION](https://www.kodak.com/en/motion/product/post/print-films/vision-color-2383-3383/) |
| VISION Premier 2393 | Higher densities and saturation relative to 2383 | [Kodak H-1-2393t](https://chookindustries.com/docs/motionpicture/kodak/lab/lab_h12393t.pdf) |
| Ektacolor Edge | Optical and digital exposure | [Edge paper overview](https://www.iphoto.net.au/legacy/aspx/kodak_edge.html) |
| Endura Premier | Four finishes in the data sheet, Y denotes silk. Availability varied by market. | [Kodak product sheet](https://business.kodakmoments.com/sites/default/files/files/products/KPROENDURAPremier-Soc_LTR_EN_LR.pdf) |
| Portra, Supra and Ultra Endura | Portrait and wedding use, relative contrast and saturation, display prints | [Kodak professional paper guide](https://filmcolors.org/wp-content/uploads/2025/11/2003KodakProfessionalCatalog_L9.pdf#page=96) and [Supra](https://www.kodak.com/global/plugins/acrobat/en/professional/products/papers/endura/supraPPI937US.pdf) |
| Black-and-White Print Film 2302 | Blue sensitivity, release prints and titles. D-97 is the developer. | [Kodak 2302](https://www.kodak.com/en/motion/product/post/print-films/black-and-white-2302-3302/) |
| Multigrade IV RC | Variable contrast, grade 00 to 5 with compatible filters | [Ilford IV RC data](https://www.freestylephoto.com/pdf/product_pdfs/ilford/Ilford_MGIVRC.pdf) |

## Artwork and checks

The picker keeps its 240 px images. The detail set uses the carton and can geometry and label art in `tools/paper-artwork`, with the Filmroom Kodachrome 64 lighting rig. The packaging is illustrative. The render used 20 mm per rig unit, a 3.72 unit orthographic camera, 628 px transparent frames and a 480 px long edge after trimming. The Android client loads these WebPs off the UI thread and shares one 4 MiB cache with the film cards.

Run `python3 tools/paper-artwork/test_static.py` to check catalog and image coverage. The Android host tests in `FilmStoryActivityHostTest` exercise both decks in one editor, including the offscreen landing target, selecting a print medium, and clearing it independently of the film.
