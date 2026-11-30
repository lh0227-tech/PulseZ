# cardpack-core

Pure Kotlin/JVM zero-Android-dependency library for lossless Character Card (V1 / V2 / V3 PNG & JSON), Lorebook / SillyTavern World Info, and Open Role ZIP package conversion.

Licensed under the [Apache License 2.0](./LICENSE).

## Features

- **PNG Card Codec (`PngCardCodec`)**:
  - Streaming PNG chunk scanner (`89 50 4E 47 0D 0A 1A 0A` header validation, stops immediately at `IEND`).
  - Case-insensitive `ccv3` / `chara` metadata extraction (`ccv3` prioritized over `chara`, with `iTXt` / `zTXt` bounded `Inflater` fallback).
  - Accurate IM-compression error detection (`COMPRESSED_BY_IM` for JPEG `FF D8 FF` and WebP `RIFF....WEBP` magic bytes).
  - Hard security caps against PNG/zlib bombs and deep JSON nesting (`<= 4 MiB` text chunk/JSON, `<= 5.5 MiB` Base64, compression ratio `<= 50`, JSON nesting `<= 32`).
  - Lossless PNG V2/V3 writer with `CRC32` calculation, replacing existing `chara`/`ccv3` chunks before `IEND`.
- **Open Card Models & Lossless Normalizer (`OpenCardModels`, `CardNormalizer`)**:
  - Parses Character Card V1, V2 (`chara_card_v2`), V3 (`chara_card_v3`), embedded `character_book` (array) / V3 `lorebook_v3`, and SillyTavern standalone World Info JSON (`entries` UID dictionary with `disable`, `selectiveLogic: 0..3`, `order`, `position`, etc.).
  - Semantic normalization: strips contract defaults and empty strings/arrays while preserving `compat` and unknown fields / `extensions` in `rawExtras`.
  - Lossless round-trip export via `toTavernV2Json()`, `toTavernV3Json()`, and `toSillyTavernWorldInfoJson()`.
- **Sanitizer & Macro Processor (`CardSanitizer`)**:
  - Strips `<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`, inline `on*=` attributes, `javascript:` / `data:` URIs, and auto-loading external `<img>` / remote Markdown images.
  - Replaces `{{char}}` / `<BOT>` / `<char>` (prioritizing V3 `nickname`), `{{user}}` / `<USER>`, `{{original}}`, and strips V3 comment/hidden macros (`{{// ...}}`, `{{comment:...}}`, `{{hidden_key:...}}`) and leading `@@`/`@@@` lorebook decorators.
  - Extracts clean 2-line summaries (`extractCleanSummary`).
- **Open Role ZIP Codec (`ZipCardPackCodec`)**:
  - Filename-agnostic `.zip` packaging & unpacking identified by internal `manifest.json` (`format = "open-role-zip"`, `formatVersion = 1`, `privacyScrubbed = true`, `compat`, `sha256`).
  - Supports `card.json`, optional `lorebook.json`, streaming `scripts/index.json` + `scripts/*.txt`, optional `assets/cover.<ext>`, and plain-text `角色简介.txt`.
  - Strict Zip Slip and Zip Bomb defenses (entries `<= 2000`, JSON `<= 4 MiB`, script chunk `<= 32 MiB`, cover `<= 16 MiB`, total decompressed `<= 64 MiB`, compression ratio `<= 50`).
