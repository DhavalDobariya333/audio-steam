# TS Audio Player & Chunk Merger (`ts-player.html`) — Design Specification

**Date:** 2026-11-27
**Status:** Draft (Pending Builder Check & User Approval)
**Output File:** `ts-player.html` (standalone offline HTML page in repo root next to `telemetry-viewer.html`)

---

## 1. Intent & Why This Exists

Audio downloads from this project arrive in two forms that standard media players and browsers handle poorly:

1. **Chunk folders** (e.g., `Realme-RMX2040_b7dd9bcc_chunks (2)`): 100+ individual `.ts` MPEG-TS audio segments (`seg_000000_...ts`, ~30s each), many carrying capture timestamps and covert device telemetry tags inside their filenames. Today, merging them requires running Node + FFmpeg CLI (`stream-downloader/combine_chunks.js`), and there is no browser player that plays a chunk folder continuously while showing which chunk is currently playing.
2. **Merged `.aac` / `.ts` downloads** (e.g., `Realme-RMX2040_b7dd9bcc (1).aac`): `server/public/pro-downloader.js` concatenates raw `.ts` segments into one blob and saves it with a `.aac` filename extension. Although named `.aac`, the file is actually concatenated MPEG-TS packets (`0x47` sync every 188 bytes) whose internal PTS timestamps reset repeatedly (e.g., 119 jumps across 1,200 PAT sections / 3,600s of 16 kHz mono AAC-LC audio). Because of that container mismatch and timestamp resets, standard browsers and desktop players fail to play or seek it reliably.

`ts-player.html` solves both problems offline in a single double-clickable HTML file: drop a `.ts` chunk folder or a merged `.ts`/`.aac` file, play and scrub smoothly across the entire timeline while tracking the currently playing chunk and its telemetry tags in real time, and losslessly merge-export all or a selected range of chunks into a standard playable audio file.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- **Zero-dependency standalone HTML:** Opens directly via `file://` in Chromium/Edge/Firefox/Safari with no backend server, no Node.js, no FFmpeg CLI, and no required CDN scripts.
- **Unified Local Input Handling:**
  - Folder picker (`webkitdirectory`) and folder/multi-file drag-and-drop for `.ts` chunk folders, sorted numerically by segment index (e.g., `seg_000000`, `seg_000001`, ...).
  - Single-file picker/drop for `.ts`, `.aac`, `.m4a` files — inspects magic bytes (`0x47` at `0, 188, 376` for MPEG-TS vs `0xFF 0xF_` for raw ADTS AAC) regardless of file extension.
  - For single concatenated MPEG-TS files (like `Realme-RMX2040_b7dd9bcc (1).aac`), automatically splits into logical chunk markers at PAT/PMT or PTS reset boundaries so the user still gets a navigable chunk list and live "Now Playing Chunk" tracking.
- **Continuous Lossless Playback & Seeking:**
  - Demuxes MPEG-TS packets (PAT -> PMT -> audio elementary PID `0x0f` / `0x11` ADTS AAC) in pure JS in the browser, extracts ADTS frames, and plays continuously without glitches across PTS resets or segment boundaries.
  - Supports Play/Pause, click/drag timeline scrubbing across the full duration, `-10s` / `+10s` skip, `Prev Chunk` / `Next Chunk`, and playback speed (`0.75x`, `1x`, `1.25x`, `1.5x`, `2x`).
- **Live "Now Playing Chunk" Card & Telemetry Decoding (Option A Layout):**
  - Prominent live card above the playback bar showing `#index / total`, exact filename, parsed timestamp (IST / UTC normalized to IST), chunk duration, and decoded telemetry badges when present in the filename (`_MN`, `_B`, `_S`, `_O`, `_D`, `_U`, `_C`, `_R`, `_V`, `_dB`, `_T`, `_M`, `_P`, `_A`, `_SIL`, matching `telemetry-viewer.html`).
  - Scrollable, clickable chunk list below the player that highlights and auto-scrolls (optional toggle) with the active playing chunk, with quick filter chips (`All`, `Speech`, `Calls`) and text search.
- **In-Browser Lossless Merge & Download:**
  - Merges all loaded chunks or a user-selected `[Start Chunk .. End Chunk]` range without re-encoding.
  - Default export format: **`.m4a` (ISO BMFF / MP4 audio-only container)** muxed in pure JS from the extracted AAC frames, ensuring accurate duration and scrubbing in Windows Media Player, VLC, Android, iOS, and browsers.
  - Secondary export options: **Clean `.aac` (raw ADTS frames stripped of MPEG-TS)** and **Merged `.ts` (raw concatenated TS segments)**.
- **Immediate Folder Merge & Verification Deliverable:**
  - After building `ts-player.html`, verify it against `C:\Users\Dell\Downloads\Realme-RMX2040_b7dd9bcc_chunks (2)` and `C:\Users\Dell\Downloads\Realme-RMX2040_b7dd9bcc (1).aac`, and also merge `Realme-RMX2040_b7dd9bcc_chunks (2)` into a playable `.m4a` file for the user.

### Non-Goals
- Connecting to the remote streaming server, WebSocket live listening, or downloading `.m3u8` URLs over the network (already handled by `server/public/downloader.html`, `pro-downloader.js`, and `telemetry-viewer.html`).
- Audio re-encoding (e.g., transcoding AAC to MP3 in JS) or waveform pre-decoding of multi-hour files into huge raw PCM buffers that crash browser tabs.
- Supporting video elementary streams inside `.ts` files (audio-only scope; non-audio PIDs are ignored safely).

### Anti-Goals
- **No external CDN runtime dependencies:** Do not rely on `unpkg.com` / `cdnjs` scripts for core demuxing, muxing, or playback — the file must work 100% offline.
- **No silent container lies:** Never export raw MPEG-TS bytes under a `.aac` or `.m4a` extension.
- **No blocking UI freeze on 1+ hour recordings:** Parsing/demuxing/muxing a 1-hour (~9 MB) or multi-hour file must keep the page responsive with clear progress feedback.

---

## 3. User-Confirmed Decisions & Layout (Option A)

1. **Location:** Single standalone file `ts-player.html` in the repository root alongside `telemetry-viewer.html`.
2. **Visual Style:** Dark telemetry-console aesthetic matching `telemetry-viewer.html` (`#07070e` / `#11121e` surfaces, `#7c5cfc` accent, `#10b981` emerald highlights, clean monospace metadata).
3. **Screen Structure (Option A — Full Player + Live Chunk Timeline):**
   - **Header & Action Bar:** App title, loaded source summary (`chunks • total duration • audio codec/sample rate`), `Open Folder`, `Open File` buttons, plus an expandable/inline **Merge & Download** bar (format selector `.m4a` / `.aac` / `.ts`, start–end chunk range inputs, `Merge & Download` action, progress indicator).
   - **Drop Zone (compact header bar once loaded):** Accepts drag-and-drop of a folder (`DataTransferItem.webkitGetAsEntry()` recursive directory scan) or `.ts` / `.aac` / `.m4a` files.
   - **Now Playing Chunk Card:** Live display of the active chunk (`NOW PLAYING CHUNK #042 / 120`, timestamp, duration, filename, decoded telemetry pills like battery/posture/speech dB/call state).
   - **Player Controls Card:** Continuous scrub bar with chunk-boundary tick markers or hover preview, current/total time (`HH:MM:SS / HH:MM:SS`), `Prev Chunk`, `-10s`, `Play/Pause`, `+10s`, `Next Chunk`, and speed selector.
   - **Chunk Timeline List:** Filterable (`All`, `Speech`, `Calls`, search box), clickable rows showing `#index`, timestamp, duration, filename/tags, and live active-row highlight so the user always sees which chunk is playing and can jump directly to any chunk.

---

## 4. Technical Constraints & Edge Cases

- **MPEG-TS Demuxing:**
  - Packet size 188 bytes (`0x47` sync byte); handle adaptation fields, payload unit start indicator (PUSI), and PES headers (`0x00 0x00 0x01`).
  - Parse PAT (PID `0x0000`) -> PMT PID -> locate audio stream (stream type `0x0f` ADTS AAC; tolerate `0x11` LATM or fallback scan for `0xFFF` ADTS sync if PMT is absent in a truncated chunk).
  - Extract complete ADTS frames (`12-bit 0xFFF` sync, 7- or 9-byte header depending on `protection_absent`, frame length `13 bits`), accumulating exact sample count (`1024` samples per AAC-LC frame) and sample rate from the ADTS `sampling_frequency_index` table so chunk durations and cumulative start/end timestamps are sample-accurate even when PTS resets every segment.
- **Concatenated Single-File Segmentation:**
  - When a single `.ts` or TS-inside-`.aac` file is loaded, split into virtual chunks at PAT boundaries (specifically when PTS resets backward or on distinct PAT/PMT segment resets — note that a single 30s segment may repeat PAT/PMT every few seconds, e.g., 10 PATs per 30s chunk in the sample file, so chunk splitting on a single file must split on **PTS backwards/discontinuity resets** or group repeated PATs with monotonic PTS into one logical ~30s chunk rather than creating 1,200 tiny 3-second rows!).
- **Lossless M4A (ISO BMFF) Muxing & Playback:**
  - Strip 7/9-byte ADTS headers to get raw AAC access units and build a standard non-fragmented `ftyp` + `moov` (`mvhd`, `trak` -> `tkhd`, `mdia` -> `mdhd`, `hdlr`, `minf` -> `smhd`, `dinf`, `stbl` -> `stsd` [`mp4a` + `esds` with AudioSpecificConfig], `stts`, `stsc`, `stsz`, `stco`/`co64`) + `mdat` file in memory.
  - This single remuxed `.m4a` Blob both plays & seeks cleanly via native `<audio>` across all browsers AND serves as the default lossless download format!
  - Handle multi-sample-rate edge case gracefully (warn user if chunks mix incompatible sample rates; fall back to segmented playback / separate downloads if needed).
  - Handle corrupt/empty `.ts` chunks gracefully (skip bad packet/chunk with a warning badge in the chunk list rather than aborting the whole folder).

---

## 5. What's Left to the Builder

- Exact CSS layout polish, responsive mobile rules, keyboard shortcuts (`Space` play/pause, `Left/Right` seek, `[`/`]` prev/next chunk), and optional follow-active-chunk auto-scroll toggle.
- Exact internal JS organization (self-contained inside `ts-player.html`, optionally verifiable via a small Node test harness that extracts or exercises the TS demuxer, virtual-chunk splitter, filename telemetry parser, and M4A muxer against the real sample files).
- Exact verification strategy (unit tests for TS demux / PTS-reset chunk grouping / ADTS-to-M4A muxer + testing on `Realme-RMX2040_b7dd9bcc (1).aac` and `Realme-RMX2040_b7dd9bcc_chunks (2)` + browser check).
