# Third-party licences

All runtime dependencies (everything shipped in the APK) are permissively licensed (Apache-2.0 / MIT / BSD / public
domain) and free of proprietary components in the `fdroid` flavor (enforced by `:app:checkFdroidClean`). Test-only
dependencies are not shipped; JUnit (EPL-1.0) is one of them. Versions are those in `gradle/libs.versions.toml`.

## Gradle catalog artifacts

| Artifact | Version | Licence | Used in |
|---|---|---|---|
| androidx.room:room-runtime / room-compiler / room-testing | 2.8.4 | Apache-2.0 | core:data |
| androidx.sqlite:sqlite-bundled | 2.6.2 | Apache-2.0 (bundles SQLite, public domain) | core:data, core:search |
| org.jetbrains.kotlinx:kotlinx-coroutines-core / -android / -test | 1.10.2 | Apache-2.0 | all modules |
| org.jetbrains.kotlinx:kotlinx-serialization-json | 1.9.0 | Apache-2.0 | core:epub, core:data, ui, app |
| org.jetbrains.compose (runtime, foundation, material3, components.resources) | 1.10.0 | Apache-2.0 | ui |
| io.coil-kt.coil3:coil-compose (with coil-core, okio: Apache-2.0) | 3.3.0 | Apache-2.0 | ui (library covers from the thumbnail cache) |
| androidx.work:work-runtime-ktx | 2.11.0 | Apache-2.0 | app (idle/charging job that finishes search indexes) |
| androidx.webkit:webkit | 1.15.0 | Apache-2.0 | app |
| androidx.activity:activity-compose | 1.11.0 | Apache-2.0 | app |
| org.jetbrains.compose.material:material-icons-core / material-icons-extended | 1.7.3 | Apache-2.0 | ui (icons, C-086; R8 strips the icons the app does not use) |
| io.legere:pdfiumandroid (with pdfiumandroid-core, pdfiumandroid-api) | 2.0.3 | Apache-2.0; bundles PDFium (BSD-3-Clause), see "PDF engine" below | app (PDF support, C-118) |
| junit:junit | 4.13.2 | EPL-1.0 | tests only (not shipped) |
| androidx.test:runner, androidx.test.ext:junit, androidx.test.uiautomator:uiautomator | 1.7.0 / 1.3.0 / 2.3.0 | Apache-2.0 | instrumented tests |

Build plugins: Android Gradle Plugin 9.1.0 (Apache-2.0), Kotlin 2.4.20 (Apache-2.0), KSP 2.3.4 (Apache-2.0),
Compose Multiplatform plugin 1.10.0 (Apache-2.0), Room Gradle plugin 2.8.4 (Apache-2.0), Gradle wrapper
(Apache-2.0). None of them is shipped.

## Transitive runtime artifacts (M9 audit)

The `fdroid` release runtime classpath (`./gradlew :app:dependencies --configuration fdroidReleaseRuntimeClasspath`,
audited 2026-11-01 on `m9b`) holds 164 modules. Besides the artifacts above (and their own sub-modules) they are:

| Group / artifact | Licence |
|---|---|
| androidx.* (activity, annotation, appcompat-resources, arch.core, autofill, collection, compose.*, concurrent, core, customview, documentfile, dynamicanimation, emoji2, exifinterface, graphics, interpolator, legacy-support-core-utils, lifecycle, loader, localbroadcastmanager, print, profileinstaller, savedstate, startup, tracing, transition, vectordrawable, versionedparcelable, window) | Apache-2.0 |
| org.jetbrains.compose.*, org.jetbrains.androidx.lifecycle / savedstate | Apache-2.0 |
| org.jetbrains.kotlin:kotlin-stdlib (+ -common), org.jetbrains.kotlinx:* | Apache-2.0 |
| org.jetbrains:annotations | Apache-2.0 |
| com.google.accompanist:accompanist-drawablepainter (via Coil) | Apache-2.0 |
| com.google.guava:listenablefuture (the empty compatibility artifact, via WorkManager) | Apache-2.0 |
| com.squareup.okio:okio (+ -jvm, via Coil) | Apache-2.0 |
| org.jspecify:jspecify | Apache-2.0 |

Added with PDF support (C-118, `v1.3-pdf1`; `fdroidReleaseRuntimeClasspath` checked 2026-11-28), through
io.legere:pdfiumandroid 2.0.3:

| Group / artifact | Licence |
|---|---|
| io.legere:pdfiumandroid, pdfiumandroid-core, pdfiumandroid-api | Apache-2.0 (bundles PDFium, BSD-3-Clause) |
| com.google.guava:guava 33.6.0-android, failureaccess 1.0.3 (via pdfiumandroid-api; R8 removes most of it) | Apache-2.0 |
| com.google.errorprone:error_prone_annotations 2.47.0, com.google.j2objc:j2objc-annotations 3.1 (annotations, via Guava) | Apache-2.0 |

No proprietary Google artifact (Play services, Firebase, Play Core, billing) is in the `fdroid` flavor
(`:app:checkFdroidClean`). Apache-2.0 is compatible with distributing the app under MIT; its NOTICE requirements are
met by this list in About → licences.

## PDF engine (C-118)

PDF pages, text and metadata come from PDFium (https://pdfium.googlesource.com/pdfium), through the Android binding
io.legere:pdfiumandroid 2.0.3 (https://github.com/johngray1965/pdfiumandroid), which ships PDFium as prebuilt native
libraries (`libpdfium.so`, `libpdfiumandroid.so`) for arm64-v8a, armeabi-v7a and x86_64. The binding is Apache-2.0;
PDFium is BSD-3-Clause, with third-party code under permissive licences. In the shipped `libpdfium.so` these are
visible: FreeType (FreeType License, BSD-style), OpenJPEG (BSD-2-Clause), zlib (zlib licence), Abseil (Apache-2.0) and
LLVM libc++ (Apache-2.0 with LLVM exception); PDFium builds also include libjpeg-turbo (IJG and BSD-3-Clause), Little
CMS 2 (MIT) and AGG 2.3 (BSD-style). None is GPL or AGPL. The licence texts follow.

### io.legere:pdfiumandroid (Apache-2.0)

Original work Copyright 2015 Bekket McClane. Modified work Copyright 2016 Bartosz Schiller.

Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
the License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
specific language governing permissions and limitations under the License.

### PDFium (BSD-3-Clause)

Copyright 2014 The PDFium Authors

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
following conditions are met:

* Redistributions of source code must retain the above copyright notice, this list of conditions and the following
disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following
disclaimer in the documentation and/or other materials provided with the distribution.

* Neither the name of Google Inc. nor the names of its contributors may be used to endorse or promote products
derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES,
INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

PDFium's own LICENSE file also carries the Apache License 2.0, which covers parts of its code; its terms are those
at http://www.apache.org/licenses/LICENSE-2.0 (the same licence as the binding above).

## npm devDependencies

Build and test tooling for `reader-web/` only; nothing from npm ships in the app except the Vite-bundled host page
code. Versions are pinned by `reader-web/package-lock.json`.

| Package | Range | Licence |
|---|---|---|
| typescript | ^5.6.0 | Apache-2.0 |
| vite | ^6.0.0 | MIT |
| vitest | ^3.0.0 | MIT |
| jsdom | ^25.0.0 | MIT |
| @types/node | ^22 | MIT |

## Vendored sources

foliate-js: MIT, pinned at commit 78914aef4466eb960965702401634c2cb348e9b1 (78914ae), vendored in
`reader-web/vendor/foliate-js/` (licence text in that directory; local changes logged in its `PATCHES.md`). Since C-131
this includes its MOBI/KF8 and FB2 converters, `mobi.js` and `fb2.js`, from the same commit (no further dependency:
KF8 font inflation uses the platform's `DecompressionStream`, and zipped FB2 is unpacked by the app).

## Bundled fonts (M4, F-071)

Shipped in the app at `assets/reader/fonts/` (source: `reader-web/src/public/fonts/`), each with its licence text
next to it. Downloaded from the google/fonts repository (`ofl/<family>/`) on 2026-10-31. The SIL Open Font License
1.1 allows bundling with any software; the fonts are not sold on their own and keep their names.

| Font | Files | Licence | Copyright |
|---|---|---|---|
| Literata (variable, roman + italic) | `literata.ttf`, `literata-italic.ttf` | SIL OFL 1.1 (`OFL-Literata.txt`) | 2017 The Literata Project Authors |
| Source Sans 3 (variable, roman + italic) | `source-sans-3.ttf`, `source-sans-3-italic.ttf` | SIL OFL 1.1 (`OFL-SourceSans3.txt`) | 2010-2020 Adobe |
| Atkinson Hyperlegible (regular, italic, bold, bold italic) | `atkinson-*.ttf` | SIL OFL 1.1 (`OFL-AtkinsonHyperlegible.txt`) | 2020 Braille Institute of America, Inc. |
| Noto Sans Math (regular; OpenType MATH table, used for `math` elements only, C-047; added in M9 from `ofl/notosansmath/` on 2026-11-01) | `noto-sans-math.ttf` | SIL OFL 1.1 (`OFL-NotoSansMath.txt`) | 2022 The Noto Project Authors |

## Our own assets

The launcher icon (a fern frond; `app/src/main/res/drawable/ic_launcher_*.xml`, generated by `tools/icon/gen_fern.py`)
is original artwork made for FernReader in M9 and is MIT like the rest of the repository. The app ships no other
images, sounds or fonts than those listed above.

