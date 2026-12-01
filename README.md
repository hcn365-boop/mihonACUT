# mihonACUT
(mihon Auto colorizing + upscaling + translation)

(README.ar.md)

**mihonACUT** is an experimental fork of [Mihon](https://github.com/mihonapp/mihon), the free and open source manga reader for Android. It adds **on-device image processing** and **translation** to the reader: colorize black-and-white pages, clean and upscale them with Anime4K models, and read OCR-translated text drawn right into the page, either while you read or in advance on downloaded chapters.

> **Status: experimental.** Built and tested on one phone only. Expect rough edges, and read the [limitations](#limitations) before you rely on it.
>
> This project is **not affiliated with** the Mihon team. It installs as a separate app and does not touch your Mihon data.

## What it adds

### While you read (real time)

- **Colorize** grayscale pages with the *Manga Light V6* model (ONNX, runs on your phone). Pages that are already in color are left alone. Options: intensity, an optional SAM guide, and a saturation boost.
- **Upscale and clean** with **Anime4K** models converted to ONNX: a *Restore* step first, then an *Upscale* step (x2 models and GAN x2/x3/x4), plus an optional final pass with the built-in ACNet model. Big pages can be shrunk first, and the size of the result is capped so the reader does not crash on huge images.
- **Translate** the text of the page and draw it back inside the bubbles:
  - OCR: **ML Kit**, **PaddleOCR (PP-OCRv6, multilingual)**, or both together.
  - Translators: ML Kit (on device), Google Translate (unofficial web endpoint), **Gemini**, **OpenRouter**, **LibreTranslate**, **LM Studio**. Requests are spaced out, retried, and paused when a service refuses them.
  - Page language: chosen by hand, or from the title tags like `(Japanese)`, or from the source language, or confirmed after OCR with ML Kit language identification.
  - Filters: remove bubbles with chosen words, remove Latin bubbles with too few different letters (with a list of words to keep), skip pages already in the target language.
  - Fonts and bubble padding.
- Pages are prepared ahead of the one you are reading, and results are cached.

### On downloaded chapters (batch processing)

- Two buttons next to each downloaded chapter: **full processing** (colorize, clean, upscale, translate) and **translation only** (also the way to retry a translation that failed).
- Optional **automatic processing after a download finishes**.
- Images are processed first and the text is translated **in batches** while the next pages are processed, so a slow translator never holds the images back.
- Options that do not conflict with each other: keep or replace the original pages, draw the translation into the images or keep it apart and draw it when reading, keep the translation in the app or as one `translations.json` file next to the chapter.
- Processed pages and translations can be deleted per chapter, per manga, or all at once.
- A shortcut in the manga screen opens the batch settings directly.

### Settings

- Separate tabs for **Colorize**, **Upscale**, **Translate**, **Performance** and **Batch**, in the reader and in the app settings.
- **Separate settings for one manga**, without changing the general ones.
- The batch processing has its **own settings**, apart from the real-time ones.
- CPU threads, optional NNAPI acceleration, memory estimate, cache size, and a reset to safe defaults that works even if a setting is so high that the reader cannot open.

## Install

1. Download the APK from the [Releases](https://github.com/hcn365-boop/mihonACUT/releases) page.
2. Install it. It sits next to Mihon; it is a different app with its own data.
3. First start, in this order:
   - **Settings → Data and storage → Storage location**: choose the downloads folder again (the permission belongs to the app).
   - Restore a backup made in Mihon if you want your library (**Create backup** in Mihon, **Restore backup** here).
   - **Settings → AI and translation**: download the models you want (see below) and switch the features on.

Requires Android 8.0 or higher, like Mihon. A recent phone is strongly recommended: the models are heavy.

## Models

The models are **not included** in the app; you download them from inside it (**Settings → AI and translation**), because of their size and licenses.

| Model | Used for | Size |
|---|---|---|
| [Manga Light V6](https://huggingface.co/sharky172/manga-light-colorizer) generator | Colorize | about 191 MB |
| [Anime4K ONNX models](https://github.com/kato-megumi/anime4kOnnx) | Restore and upscale | small, downloaded one by one when chosen |
| ACNet | Optional final pass | included with the app |
| PP-OCRv6 small | OCR (included with the app) | about 21 MB |

Some of the Hugging Face and GitHub links can change; every link is editable in the settings.

## Limitations

- **Experimental.** Not tested on many devices. The NNAPI acceleration and the speed of the heavier models have not been measured.
- **Heavy**: colorizing and upscaling use a lot of CPU, memory, battery and storage. Large pages are skipped by the size limits.
- Batch processing works on chapters **downloaded as folders**. CBZ files are not supported.
- If you choose to **replace the original pages**, it cannot be undone.
- OCR has no models for Arabic, Cyrillic, Thai or Devanagari. Korean needs an extra PaddleOCR model.
- The **Google Translate** option uses an unofficial endpoint: it has no published limits and may block you. For heavy use prefer ML Kit, Gemini, or a server of your own.
- Machine translation and OCR make mistakes, and the text drawn into a page will not be perfect.
- Tracker login links (`mihon://…`) are the same as Mihon's. If both apps are installed, Android may ask which one to open.

## Privacy

- Pages are processed **on your phone**. The only thing that leaves the phone is the **text** sent to the translation service you choose (not for ML Kit, which is on device).
- API keys are kept in the app's own settings on the phone.

## Updates

The app checks the Releases of this repository. Release tags are numbers like `v0.20.5`, and a release carries **one** APK.

## Build

The project builds like Mihon (Gradle). Pushes are built with GitHub Actions. See the [Mihon contributing guide](https://github.com/mihonapp/mihon/blob/main/CONTRIBUTING.md) for the project layout.

## Issues

Open an issue with your phone model, Android version, the app version (**More → About**), what you did, and, if the app crashed, the log (**Settings → Advanced → Dump crash logs**).

## Credits and licenses

mihonACUT is a derivative of Mihon, licensed under the **Apache License 2.0**, like Mihon (see [LICENSE](LICENSE)).

- [Mihon](https://github.com/mihonapp/mihon) and [Tachiyomi](https://github.com/tachiyomiorg/tachiyomi): the reader this app is built on.
- [TachiyomiAT](https://github.com/mcnrce/TachiyomiAT): the translation work this app started from (OCR, translators).
- [Manova-translator](https://github.com/BROWSER40/Manova-translator)Some translation features like OCR Engines and Translation Engines
- [Manga Light colorizer](https://huggingface.co/sharky172/manga-light-colorizer) by sharky172: the colorizing model. Its license is **CC BY-NC-SA 4.0: non-commercial use only**.
- [CManga](https://github.com/cliecy/CManga) (GPL-3.0): studied to understand how the colorizer model is run. No code is copied.
- [Anime4K](https://github.com/bloc97/Anime4K) by bloc97 and its ONNX versions by [kato-megumi](https://github.com/kato-megumi/anime4kOnnx).
- [PaddleOCR PP-OCRv6](https://huggingface.co/collections/PaddlePaddle/pp-ocrv6) (Apache-2.0).
- [ONNX Runtime](https://github.com/microsoft/onnxruntime), [OpenCV](https://opencv.org), [Google ML Kit](https://developers.google.com/ml-kit).
- The comic fonts that ship with the app have their own licenses. Check them before you redistribute the app.

## Disclaimer
the project vibcoded with cloud ai(free)
The owner of repository have no connection with any content provider, and the app hosts no content. Use translation services under their own terms.
