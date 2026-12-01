# ADR 0002: PDF engine and how PDFs plug into the reader (C-118)

- Status: Proposed (spike, 2026-11-28, branch `v1.3-pdfspike`)
- Inputs: spec C-118 (`~/Projects/epub-reader-spec/clarifications.md`); the spike app in `spikes/pdf-spike/`
- Owner priority: battery first, then speed

## Decision (recommended)

Use **PDFium through `io.legere:pdfiumandroid:2.0.3`** (Apache-2.0 binding, PDFium BSD-3-Clause), pinned and wrapped
behind our own `PdfEngine` interface. Draw PDF pages in a **native Android view** (bitmaps, no WebView). That view
sits behind a `ReaderPort` that speaks the existing bridge protocol, so `ReaderController`, search, bookmarks and
highlights keep their current flow. PDF positions are a new locator string kept in the existing `cfi` columns, with
`spineIndex` = page index.

The platform `PdfRenderer` is a little faster at rendering on API 37. It is not usable as the only engine: it has no
outline and no metadata, and has text, search and selection only on API 35+ (our minSdk is 26). `androidx.pdf` needs
minSdk 28, is beta and brings its own viewer UI. pdf.js in the WebView would cost more CPU per page, which hurts the
battery goal.

## Candidates

| | PDFium (pdfiumandroid 2.0.3) | Platform PdfRenderer | androidx.pdf 1.0.0-beta01 | pdf.js in WebView (foliate) |
|---|---|---|---|---|
| Licence | Apache-2.0 binding; PDFium BSD-3 (bblanchon/pdfium-binaries packaging MIT) | Platform | Apache-2.0 | Apache-2.0 (pdf.js), MIT (foliate adapter) |
| Runs at minSdk 26 | Yes (native code needs 26) | Render only, API 21+ | **No: minSdk 28** | Yes |
| Text, char rects, search | Yes, every API level | **API 35+ only** (PdfRendererPreV on 31–34 with SDK ext 13) | Yes (on the platform renderer) | Yes (text layer) |
| Outline / metadata | Yes / yes | **No / no** | No outline API found | Yes |
| Links | Yes (`getPageLinks`, web links) | API 35+ | Yes | Yes |
| Password detection | `PdfPasswordException` (verified) | `SecurityException` | Password dialog | Yes |
| Tile render (sub-rect at zoom) | Yes (`renderPageBitmap` start offset / matrix) | Yes (matrix + clip) | Internal | Canvas |
| 16 KB pages | arm64 + x86_64 LOAD aligned 0x4000 (verified with readelf; loads on the 16 KB emulator image) | n/a | No .so | n/a |
| Size (arm64) | +5.35 MB APK (measured) | 0 | ~1.7 MB AARs + Material/RecyclerView | +1.7 MB JS (+3.4 MB optional cmaps, fonts, wasm) |
| Maintenance | One maintainer, active (2.0.3 2026-07-26, last commit 2026-11-10) | Google | Google, beta | Mozilla; foliate's PDF adapter is "experimental" |

Other PDFium bindings: barteksc/PdfiumAndroid is dead (2018). oothp/PdfiumAndroid (16 KB, PDFium 133) was last
published 2025-05. Some other forks are not aligned. pdfiumandroid is the only maintained one with the API surface we
need. Its 3.0.x line is alpha; stay on 2.0.x.

## Measurements

Setup:

- Emulator Medium_Phone: API 37, **16 KB page image**, x86_64, 1080×2400, host GPU.
- Host was 85–94 % idle during the runs (vmstat). Two bench runs and five open runs per engine.
- Test file: `corpus/pdf/moby-374.pdf`, **374 pages, 1.25 M chars, 147 outline entries**. It is public-domain
  Moby-Dick from the corpus EPUB, made with LibreOffice and git-ignored. Rebuild steps are in `spikes/pdf-spike/README.md`.
- Pages are rendered fitted to the width at 1080×1397, ARGB_8888.
- All numbers are x86_64 emulator numbers. **arm64 phone numbers are not measured.**

| Measure | PDFium | Platform PdfRenderer |
|---|---|---|
| Library load (once per process) | 4–10 ms | 0 |
| **Open + render page 1 + first frame on screen** (5 cold processes) | **52 / 63 / 63 / 65 / 104 ms** | 74 / 88 / 90 / 106 / 138 ms |
| Same, from process start (cold app) | 166–335 ms | 270–503 ms |
| Open document (warm) | 16 ms | 1.5 ms (lazy) |
| Render a page at screen size, median (p90) | 12–13 ms (14–35) | 6–8 ms (8–31) |
| Zoom 2× full-page bitmap 2160×2794 (23 MB) | 21.5 ms | 11–16 ms |
| Zoom 3× full-page bitmap 3240×4191 (**52 MB**) | 43 ms | 34 ms |
| Zoom 3× viewport tile 1080×2400 (10 MB) | 18 ms | 14–17 ms |
| Text of all 374 pages | 1.12 s (3 ms/page) | 0.78–1.30 s (API 35+ only) |
| Engine search "whale", all pages (1705 hits) | 1.13–1.24 s | 0.77 s (API 35+ only) |
| Plain Kotlin search over the extracted text | 13 ms | 13 ms |
| Rects for a 300-char selection | 3.1–3.6 ms (3–6 rects) | 2.1 ms (API 35+ only) |
| Char index at a point | 0.1 ms | not wired |
| Native heap after 100 renders / after the full text pass | +9 MB / +15 MB (PSS +23.5 MB) | +8.6 MB / +11 MB (PSS +28 MB) |

Spike viewer (PDFium, release build, page plus both neighbours pre-rendered):

- **Page turn, tap to frame: 6–19 ms.** The turn swaps in a bitmap that is already rendered, then renders the new
  neighbour in 8–19 ms.
- Double-tap 2.5× zoom: the scaled screen bitmap shows at once. The sharp viewport tile lands 113–128 ms later; the
  bench tile is 14–18 ms, so most of that is the 10 MB bitmap allocation and a duplicate render in the spike.
- Long-press: the char hit test plus 40-char rects take 8 ms. The rects line up with the glyphs at 2.5×.
- **A still page draws nothing:** `gfxinfo` counted 0 frames in 10 s.
- Visually verified: render, zoom tile and selection overlay.

APK size, arm64 release with R8 (spike flavours `pdfium` minus `bare`):

- **+5.35 MB on disk.** `libpdfium.so` is 4.74 MB and `libpdfiumandroid.so` 0.44 MB; both are stored uncompressed, as
  required for page-aligned loading. The binding, Guava and coroutine bits add +0.39 MB dex (the app already ships
  coroutines, so less in practice).
- About **+2.7 MB as a compressed download**.
- A universal APK with all four ABIs would carry 18.2 MB of .so. See Risks.

C-118 targets:

- **"300-page text PDF opens to first page in < 1 s": met with a wide margin** (≈ 60–100 ms in-app, ≤ 0.34 s even from
  a cold process).
- "Page turns instant": met by pre-rendering the neighbours.
- "Nothing drawn on a still page": met by construction (a View that draws only on invalidate).

## Licence verdict

**OK for MIT distribution.**

- The binding is Apache-2.0. PDFium is BSD-3-Clause with some Apache-2.0 third-party code. The packaging of the
  bblanchon binaries is MIT.
- Obligations: ship the licence texts and notices in `docs/licenses.md` (the binding's LICENSE file includes the
  PDFium notice).
- No GPL/AGPL anywhere in the dependency tree: `pdfiumandroid`, `-core`, `-api`, `geokt` (Apache-2.0), Guava
  (Apache-2.0).
- The fdroid flavour stays clean (no Google Play artifacts).
- F-Droid prefers native code built from source. The prebuilt PDFium .so may need an F-Droid build recipe (build
  pdfium-binaries from source) or a scanner exception. This is **not checked**, and it is a decision for the gatekeeper.

## Risks

1. **Single-maintainer binding.** Mitigations: Apache-2.0, a small JNI layer, pinned version. All use goes through our
   `PdfEngine` interface, so a fork or our own JNI over bblanchon binaries can replace it in one module.
2. **The binding's POM is incomplete.** It uses kotlinx-coroutines without declaring them (R8 failed with missing
   classes until coroutines were on the classpath; the app already has them). It also pulls Guava, which R8 strips.
3. **PDFium version provenance.** The binaries come from bblanchon builds of about Feb 2026; the exact Chromium branch
   is unverified. PDFium parses untrusted files in our process, so a crash is an app crash. Mitigations: keep the
   binding updated, treat updates as security updates, and catch all exceptions around open (R-002). An isolated
   render process is possible later and is not needed now.
4. **PDFium is not thread-safe.** The binding takes a global lock. A search-index build and a page render share it,
   so index one page per lock hold (3 ms) and a render waits at most a few ms.
5. **Universal APK / F-Droid size.** All four ABIs add 18.2 MB. Use ABI splits (AAB on Play does this already).
   Decide whether F-Droid ships per-ABI APKs (gatekeeper).
6. **Device numbers.** Everything was measured on the x86_64 emulator. Low-end arm64 phones may render 2–3× slower,
   which still fits: a turn shows a pre-rendered bitmap.
7. **Memory at deep zoom.** A full-page bitmap at 3× is 52 MB, so never allocate it. Render only the viewport (tiles)
   at the zoom and keep the screen-fit bitmap as the backdrop.

## How PDFs plug into the current architecture

Today, `ReaderController` (ui, commonMain) drives the reader only through `ReaderPort` (the bridge messages
`ToWeb`/`FromWeb` in `ui/.../reader/bridge/Protocol.kt`) and `BookOpenerPort`. `ReaderEngine` (app) implements the
port with the WebView, and `ReaderSurface` shows it.

Plan: a **`PdfReaderEngine : ReaderPort`** in app that owns a native `PdfPageView`, and a `ReaderSurface` that shows
that view instead of the WebView when the open book is a PDF. The engine answers the same messages:

- `open` → `opened` with `fixedLayout = true`, `sections = pageCount`, and the TOC from the outline.
- turns → `relocate` with `sectionIndex = page` and `page`/`pages`.
- `painted`, `tap`, `selection` and `annotationTapped` as the WebView sends them.
- `goToText`, `addAnnotation`, `setAnnotations` and `setSettings` handled natively.

So the controller, PositionWriter, bookmarks, search panel, highlights list, export and backup keep working with
small changes. The fixed-layout path from C-087 already makes book pages = the book's own pages.

**PDF locator** (stored in the existing `cfi` columns, `spineIndex` = page index):

- Position: `pdf:p=12;z=1.0;x=0;y=0`
- Range: `pdf:p=12;c=100-240`, with char indices from PDFium's text page.
- A `LocatorOrder` comparator wraps `CfiOrder` (core/data) and orders `pdf:` strings by page, then char.

## Implementation plan (in order; each part is one agent, with tests per part)

### Part 1: Engine, library import, cover, metadata

- New KMP module `core/pdf`:
  - commonMain holds the `PdfEngine` interface: open (password → typed failure), pageCount, page sizes, outline,
    metadata, render(page, bitmap, viewport), text(page), rects(page, range), charAt, links.
  - It also holds the locator format and `LocatorOrder`, with unit tests.
- The Android implementation goes in `app/.../pdf/PdfiumEngine.kt`:
  - It runs on one dedicated thread (`BackgroundThreads.kt`).
  - Dependencies: `io.legere:pdfiumandroid:2.0.3` plus coroutines in `gradle/libs.versions.toml`.
- `FileStorageWalker` (core/data jvmSharedMain): also accept `*.pdf`.
- `Scanner.load` (core/data): dispatch by extension to an injected `PdfMetadataReader`:
  - Title and author come from metadata, else the file name.
  - Identity: `BookIdentity` from the PDF trailer `/ID` if the binding exposes it, else a digest of size + head/tail
    bytes. **Decide in the part and test.**
- `BookEntity`: add a `format` column, with a Room migration 9 → 10, `LibraryRow`/`LibraryBook` and `Backup.kt`.
- `CoverExtractor` (app): render page 1 at the thumbnail width for PDFs.
- `AndroidManifest`: `application/pdf` and `*.pdf` in the open-with and VIEW filters.
- Password-protected PDFs get a clear scan failure: a new `FailReason`, plus the copy in `ui/Copy.kt`.
- `docs/licenses.md`: PDFium, pdfiumandroid, geokt and Guava notices.
- Build: ABI splits for release.
- Tests: walker/scanner unit tests with generated PDFs (tiny PDFs written by a test helper, no copyrighted files);
  the instrumented library import.

### Part 2: Reader view (pages, scroll mode, gestures, zoom, position)

- `PdfReaderEngine : ReaderPort` and `PdfPageView` (app):
  - Pages mode: one page fitted, with the same tap zones and swipes as EPUB. Reuse the `SwipeDirection` and
    `PageAnimation` settings; the slide is a translate of two bitmaps.
  - Scroll mode: a vertical strip that keeps bitmaps only for visible pages ±1.
  - Pinch and double-tap zoom with pan: draw the screen-fit bitmap scaled at once, then a viewport tile at the zoom
    level, re-rendered when a pan or pinch ends.
- `ReaderSurface` / `MainActivity`: choose the surface by book format. The WebView stays pre-warmed for EPUB.
- `BookOpener` (`BookOpenerPort`): PDF branch:
  - The session holds a PFD and an engine document.
  - `bookPages()` returns page n = PDF page n.
  - `sectionStats` gives chars per page, so the slider and progress work.
- `ReaderController`: the PDF locator in `relocate`/resume. The position (page, zoom, offset) is saved and restored
  through `PositionWriter`. Indicator: "page n of N".
- Contents: the outline goes into `TocItem` (href = `pdf:p=N`, depth); "No contents" when it is empty
  (`ContentsPanel`).
- Links: internal links go to a page (F-042 history if cheap); external links use the existing `ExternalLinkOpener`.
- Tests: controller tests with a fake PDF port (the protocol is the same); the instrumented open and turn; a bench
  hook (`Probe` `painted`) so `tools/bench_open.sh` can time "300-page PDF < 1 s".

### Part 3: Display themes, dim, battery

- Theme as a `ColorMatrixColorFilter` on the page paint at draw time, with no re-render:
  - Light: as is.
  - Dark and Black: inverted colours (Black clamps the inverted paper to pure black).
  - Sepia: a tint matrix.
- Extra dim (C-110): the same `dim` factor, applied in the same colour matrix.
- Brightness (C-109): already in the app.
- `DisplayTab` / `ReaderSheet`: hide font, size, margins, spacing and alignment for PDFs.
- Battery Saver (C-107): no neighbour pre-render beyond the next page; page animation none.
- Background pause (C-113): cancel render jobs, keep only the visible bitmap, and close cached PDFium pages on
  `onTrimMemory`.
- Measure with `tools/power` as in `docs/power-audit.md`: a still page draws 0 frames, and a turn costs one render
  (~12 ms on the emulator).
- As built: `PdfPageColors` (ui) composes theme and dim into one 4x5 matrix. Dark and Black invert lightness and keep
  hues (plain inversion, then a 180° hue rotation, folded into the same matrix), then map black..white onto the theme's
  paper..text; Black paper is exactly #000. Plain and hue-keeping inversion are the same filter with other numbers, so
  their draw cost is identical; filter vs none measured no difference in drag frames on the emulator (p50/p90 16 ms
  both). A theme or dim change redraws once with no render. Battery Saver prefetches only the next page. In the
  background the view cancels its render and schedules nothing; `onTrimMemory(BACKGROUND)` keeps only the visible
  bitmaps and closes PDFium's open pages (`PdfDocument.releasePages`). The sheet hides text size, font, line spacing,
  margins, alignment, chapter stops and Page numbers for PDFs.

### Part 4: In-book search

- `PdfBookText : BookText` (core/search's interface): section = page, `ExtractedText` from `PdfEngine.text(page)`,
  with offsets = PDFium char indices (1:1, no normalisation that shifts offsets).
- Index through the existing `SearchIndexes`/`IndexBuilder`/`SearchIndexWorker` (FTS5). Do not use PDFium's
  `FPDFText_Find`: 1.1 s per query against the index's milliseconds.
- `BookSearch` (app): pick `PdfBookText` for PDFs.
- `goToText(sectionIndex = page, offset, length)`: the PDF engine goes to the page and draws the hit rects (with a
  zoom-to-hit if it is off screen).
- A scanned PDF (0 chars over all pages, found by the first index pass or a quick 5-page probe at open) shows
  "no searchable text" in `SearchPanel` (new copy).
- Tests: unit tests for `PdfBookText` offsets; jump-to-match on the device.

As built (v1.3-pdf4):

- `PdfBookText` lives in core:search (which now depends on core:pdf). A page's text keeps PDFium's length: control
  characters other than line breaks and the non-characters U+FFFE/U+FFFF become spaces, nothing is removed. One index
  row per page (cut after a line break when a page is over `TextExtractor.MAX_SEGMENT`); a blank page has no row.
  `PdfDocument.text` takes a priority: the index reads at background priority, and a page the reader does not have
  open is opened for that call only, so indexing never evicts the reader's open pages.
- The build starts as an EPUB's does: after the open's other work, and again from any search (`ensureIndex`); a search
  before it is complete waits for each committed page (the same `SearchIndexes.search` path). A PDF closed mid-build is
  finished by `SearchIndexWorker` (idle and charging), which opens PDFs with the engine at background priority.
- No text: `SearchPort.textLayer` (only PDFs answer). Text in the index, or in the first five pages (probe), is text;
  otherwise the panel says "This PDF has no searchable text." until a text page turns up, for good once the finished
  index holds no row.
- The hit is an orange outline (the EPUB reader's colour and width), not coloured by the theme. As for EPUB it stays
  until the next hit or the book closes (a turn does not clear it; `clearSearchHighlight` does). Pages mode turns to the
  hit's page fitted, or keeps the zoom when the reader is zoomed; Scroll mode keeps the zoom; either way the view moves
  to centre the hit only when it is not wholly on screen (`PdfHitView`). The view does not zoom in to a hit.
- Links: the page's links are read once per page when it comes to rest. A tap within 2 dp of a link's box follows it
  at once (no double-tap wait); elsewhere a tap is a tap. Internal: the position goes on the followed-links history
  (`history`, `back`) as for EPUB links. External: `externalLink`, so "Confirm external links" applies. A link the
  binding reports with page -1 has no page (URI links).
- Not done here: a word hyphenated across a line break was not found as one word. Done in part 5 (`PdfText`).

### Part 5: Selection and highlights

- Long-press → `charAt` → expand to the word. Handles (native drawables) drag by `charAt`. The selection menu
  (Copy/Share/Highlight/Note) reuses `SelectionActionHandler` and `TextActions` as a floating ActionMode on the
  native view.
- Emit `FromWeb.Selection(text, cfi = pdf range locator, sectionIndex = page)`. `ReaderController` then stores it
  through `AnnotationStore` unchanged. Use `LocatorOrder` where `CfiOrder` sorts.
- Draw highlights and underlines from `rects(page, range)`, cached per page. A tap inside → `annotationTapped`.
- Highlight list, notes, export and backup work through the existing code. The chapter label is the outline entry
  for the page.
- **Gatekeeper decision:** may a selection span two pages (Scroll mode)? The spike assumes one page per highlight.
  Decided in C-118 (6): yes in Scroll mode (one highlight, one list entry); in Pages mode it stays on its page.
- Tests: locator round-trip, ordering, instrumented highlight survives reopen.

As built (v1.3-pdf5):

- `PdfSelection` (core:pdf) is the pure model: first and last char (`PdfCharPos`, page + PDFium index, both included),
  the `pdf:` range (`pdf:p=12;c=100-13:40` across pages), per-page segments, the word under a long press, handles that
  never cross, word-wise growth while the long-pressed finger stays down, and Pages mode's clamp to the page.
- `PdfText` (core:pdf): PDFium writes a hyphen it finds at a line end as U+FFFE in place of the hyphen and the line
  break ("docu\uFFFEment", seen on the device); a printed hyphen followed by a line break is handled too. Either,
  between a letter and a lower-case letter, is a *join*: part of its word for a long press, left out of copied and
  shared text, and indexed whole. The index text keeps the page's length (the joined word is written whole, padded with
  spaces after it) and `IndexText` maps a hit's offsets back; locators always keep PDFium's indices. A U+FFFE that is not
  a join is copied as "-". Search indexes made by part 4 hold the old text until rebuilt (v1.3 is unreleased).
- `PdfMarks` (app) on `PdfPageView`: a long press asks `charAt` once and selects the word; the platform's text-select
  handle drawables move the ends. A handle drag asks `charAt` per move (a wider tolerance between lines; past a page's
  top or bottom edge, its first or last char) and the selection's rects only when the char changed, one request at a
  time. In Scroll mode the drag may cross a page break on screen (no auto-scroll at the screen's edge). A tap with a
  selection only ends it; a turn in Pages mode or a mode change ends it.
- The menu is a floating action mode on the view with the EPUB items (Highlight, Underline, Search in book, Copy,
  Share; `SelectionActionHandler`, so the controller acts as for EPUB), then the PROCESS_TEXT activities the app can see
  (no `<queries>` was added, so the same ones the WebView's menu sees). Its content rect includes the handles, so the
  toolbar never covers them.
- `selection` carries the range as its CFI, the start page as its section and the copy text (pages joined by a line
  break). The controller labels a PDF highlight with its own page's outline entry (`pdfChapterHref`), not the page under
  the indicator. Store, list order (`LocatorOrder`), export and backup needed no change.
- Marks are drawn from `rects` read once per page when the page comes near (visible ±1 and an incoming slide), kept as
  paths in PDF points (rects unioned: overlapping line boxes are not drawn twice), so zoom, pan and slides only change the
  canvas matrix. Colours: `PdfPageColors.mark`, the EPUB look: the swatch colour, not run through the page's matrix, at
  0.3 opacity (0.4 on Dark and Black), underlines opaque and 2 dp when fitted; Extra dim dims them with the page. A
  colour change repaints with no engine call. A tap on a mark (after links) is `annotationTapped`.
- `rects` stops at the page's last char for an end past it (a highlight running on to the next page).
- Battery: no animation or polling; a still selection or page draws no frames (instrumented check).

## Link destinations (C-132 (5))

The binding reports a link's page but not where on the page it points (the destination's view: XYZ point, FitH top,
FitR rect, ...). `app/src/main/cpp/pdfdest.c` (library `fernpdfdest`, built with ndk-build from the pinned NDK; no
CMake) reads it with PDFium's own `FPDFLink_GetDest` / `FPDFAction_GetDest`, `FPDFDest_GetView` and
`FPDFDest_GetLocationInPage`, looked up with `dlsym` in the `libpdfium.so` the binding ships and has loaded: it links
against nothing of PDFium and adds ~5 KB per ABI. It gets the page's link handles from the binding's
`NativePageContract.getPageLinks` (pdfiumandroid-core, declared explicitly at the same pinned version) and the document
from the binding's `DocumentFile`, whose first member is the `FPDF_DOCUMENT` (2.0.3's natives read it the same way).
`PdfiumPages.java` reaches the binding's Kotlin-internal page getter. A binding update must re-check both; the
instrumented `PdfLinkDestinationTest` reads every kind of destination through the real engine. If the shim fails to
load, links still go to their page's top. Policy (`PdfLinkView`): the destination's point lands 16 dp below the
screen's top; XYZ keeps the reader's zoom (the file's zoom is relative to the page's real size, not to this reader's
fit); the Fit kinds go to zoom 1; FitR zooms to its rectangle. F-Droid builds need the NDK (`ndk:` in the metadata).

## Spike code

`spikes/pdf-spike/` is a standalone Gradle project, throwaway, and not part of the app build:

- `Engine.kt`: the interface and the platform renderer.
- `src/pdfium/.../Flavour.kt`: the PDFium engine.
- `MainActivity.kt`: the open and bench modes.
- `PageView.kt`: a viewer with pre-rendered neighbours, tap turns, zoom tiles, long-press selection and colour filters.

How to run it is in `spikes/pdf-spike/README.md`.
