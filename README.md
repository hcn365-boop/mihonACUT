<div align="center">

<a href="https://mihon.app">
    <img src="./.github/assets/mihonACUT-logo-512.png" alt="Mihon logo" title="Mihon logo" width="80"/>
</a>

# mihonACUT
*(mihon Auto colorizing + upscaling + translation)*

> **Status: Experimental.** Built and tested in a limited setup. Expect rough edges, and read the [limitations](#limitations) before relying on it.
>
> **mihonACUT** is an independent, experimental fork of [Mihon](https://github.com/mihonapp/mihon) and is **not affiliated with** the Mihon team. It installs as a separate app with its own data.
</div>

## What It Adds

### While You Read (Real Time)
- **Colorize:** Colorize grayscale pages using the *Manga Light V6* ONNX model on-device while leaving already-colored pages untouched, with options for intensity, optional SAM guidance, and saturation boost.

  <p align="center">
    <img src="./.github/assets/colorize_sample1.jpg" width="45%" alt="Colorize sample 1" />
    <img src="./.github/assets/colorize_sample2.jpg" width="45%" alt="Colorize sample 2" />
  </p>

- **Upscale & Clean:** Restore and upscale pages using **Anime4K** ONNX models (restoration step followed by x2 or GAN x2/x3/x4 upscaling) plus an optional ACNet pass, with pre-shrinking for large pages and output size caps to prevent reader crashes.
- **Translate:** Detect and translate bubble text directly onto the page:
  - **OCR:** **ML Kit**, **PaddleOCR (PP-OCRv6, multilingual)**, or both combined.
  - **Translators:** ML Kit (on-device), Google Translate (unofficial web endpoint), **Gemini**, **OpenRouter**, **LibreTranslate**, and **LM Studio**, with request spacing, retries, and pause handling when rate-limited or refused.
  - **Language & Filters:** Manual selection, title tags (such as `(Japanese)`), source language, or post-OCR ML Kit language detection; filter out bubbles matching chosen words, filter short Latin bubbles (with a keep-list), and skip pages already in the target language.
  - **Appearance & Caching:** Custom fonts, bubble padding, ahead-of-time page preparation, and result caching.

### On Downloaded Chapters (Batch Processing)
- **Quick Actions:** Per-chapter buttons for **full processing** (colorize, clean, upscale, translate) and **translation only** (also useful for retrying failed translations).
- **Auto-Processing:** Optional automatic processing right after a download completes.
- **Batch Pipeline:** Images are processed first while text is translated in batches so slower translation services do not block image preparation.
- **Flexible Storage:** Keep or replace original pages, burn translations into images or keep them separate for on-the-fly rendering, and store translations in-app or as `translations.json` alongside the chapter.
- **Cleanup & Shortcuts:** Delete processed pages and translations per chapter, per manga, or all at once, with a direct shortcut to batch settings from the manga screen.

### Settings
- Dedicated tabs for **Colorize**, **Upscale**, **Translate**, **Performance**, and **Batch** in both the reader and app settings.
- Per-manga overrides without altering global defaults, plus separate settings for batch processing vs. real-time reading.
- Controls for CPU threads, optional NNAPI acceleration, memory estimates, cache size, and a safe-defaults reset that can recover if an extreme setting prevents the reader from opening.

## Install

1. Download the APK for your device architecture (such as `arm64-v8a` or `universal`) from the [Releases](https://github.com/hcn365-boop/mihonACUT/releases) page.
2. Install the APK alongside Mihon.
3. On first launch, follow this order:
   - Go to **Settings → Data and storage → Storage location** and select your downloads folder (storage permissions are app-specific).
   - Restore a Mihon backup if you want to bring over your library (**Create backup** in Mihon → **Restore backup** in mihonACUT).
   - Go to **Settings → AI and translation** to download the models you need and enable features.

Requires **Android 8.0 or higher**. A capable device with sufficient RAM and storage is strongly recommended due to heavy on-device models.

## Models

Models are **not bundled** by default (except lightweight included components noted below) and can be downloaded from **Settings → AI and translation**:

| Model | Purpose | Approx. Size / Notes |
|---|---|---|
| [Manga Light V6](https://huggingface.co/sharky172/manga-light-colorizer) generator | Colorizing | ~191 MB |
| [Anime4K ONNX models](https://github.com/kato-megumi/anime4kOnnx) | Restoration & upscaling | Small models; downloaded individually as selected |
| ACNet | Optional final pass | Included with the app |
| PP-OCRv6 small | OCR | Included with the app (~21 MB) |

Model URLs can change over time and are configurable in the settings.

## Limitations

- **Experimental stability:** Testing has been limited; NNAPI acceleration and heavy model speeds vary across devices.
- **High resource usage:** Colorizing, upscaling, and OCR consume significant CPU, RAM, battery, and storage; oversized pages may be skipped by safety limits to avoid out-of-memory crashes.
- **Folder downloads only:** Batch processing supports chapters downloaded as folders, not `.cbz` archives.
- **Destructive option:** Replacing original pages cannot be undone.
- **OCR language coverage:** No built-in models for Arabic, Cyrillic, Thai, or Devanagari;no PaddleOCR for Korean it will back to mlkit ocr if you choose paddle.
- **Unofficial Google Translate endpoint:** Has no published rate limits and may temporarily block requests; prefer ML Kit, Gemini, or a self-hosted endpoint for heavy usage.
- **Accuracy:** OCR and machine translation are imperfect and may produce visual or text errors.
- **Shared URI scheme & storage separation:** Tracker links (`mihon://…`) may prompt you to choose between Mihon and mihonACUT when both are installed. Keep separate storage/library paths if running multiple builds or forks to avoid conflicts.

## Privacy

- Page processing runs **on-device**. Only text sent to your chosen translation provider leaves the device (ML Kit runs locally).
- API keys are stored locally in the app's settings on your device.

## Updates

The app checks the [Releases](https://github.com/hcn365-boop/mihonACUT/releases) of this repository for new builds and tags.

## Build

Built with Gradle like Mihon and automated via GitHub Actions. See the [Mihon contributing guide](https://github.com/mihonapp/mihon/blob/main/CONTRIBUTING.md) for general project structure.

## Issues

When opening an issue, include your device model, Android version, app version (**More → About**), steps to reproduce, and crash logs (**Settings → Advanced → Dump crash logs**) if applicable.

## Credits and Licenses

`mihonACUT` is a derivative work based on [Mihon](https://github.com/mihonapp/mihon) and [Tachiyomi](https://github.com/tachiyomiorg/tachiyomi), licensed under the **Apache License 2.0** (see [LICENSE](LICENSE)).

- [TachiyomiAT](https://github.com/mcnrce/TachiyomiAT): initial translation/OCR inspiration and features.
- [Manova-translator](https://github.com/BROWSER40/Manova-translator): OCR and translation engine ideas/features.
- [Manga Light colorizer](https://huggingface.co/sharky172/manga-light-colorizer) by sharky172: colorization model (licensed under **CC BY-NC-SA 4.0** — non-commercial use only).
- [CManga](https://github.com/cliecy/CManga) (GPL-3.0): referenced for understanding colorizer execution flow (no code copied).
- [Anime4K](https://github.com/bloc97/Anime4K) by bloc97 and ONNX conversions by [kato-megumi](https://github.com/kato-megumi/anime4kOnnx).
- [PaddleOCR PP-OCRv6](https://huggingface.co/collections/PaddlePaddle/pp-ocrv6) (Apache-2.0).
- [ONNX Runtime](https://github.com/microsoft/onnxruntime), [OpenCV](https://opencv.org), and [Google ML Kit](https://developers.google.com/ml-kit).
- Bundled comic fonts carry their own respective licenses; verify them before redistributing.

## Disclaimer

This project was built with free cloud AI assistance. The repository owner has no affiliation with any content provider, and the app does not host or distribute copyrighted content. Please use third-party translation services in compliance with their respective terms of service.
