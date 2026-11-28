# PDF engine spike (v1.3, C-118): throwaway

Findings and numbers: `docs/decisions/0002-pdf-engine.md`. Nothing here is a dependency of the app.

Flavours: `pdfium` (io.legere:pdfiumandroid 2.0.3, plus the platform renderer) and `bare` (platform PdfRenderer only).
`assembleRelease` builds both; their arm64 APKs give the size delta of the binding.

    cd spikes/pdf-spike && echo "sdk.dir=$HOME/Android/Sdk" > local.properties
    GW_DIR=$PWD ~/.cache/trackA/gw.sh assembleRelease
    adb install -r app/build/outputs/apk/pdfium/release/app-pdfium-x86_64-release.apk
    adb shell mkdir -p /sdcard/Android/data/spike.pdf/files
    adb push ../../corpus/pdf/moby-374.pdf /sdcard/Android/data/spike.pdf/files/
    adb shell am start -S -n spike.pdf/.MainActivity --es mode open|bench|view --es engine pdfium|platform --es file moby-374.pdf
    adb logcat -s PDFSPIKE

The `bare` app is `spike.pdf.bare` (component `spike.pdf.bare/spike.pdf.MainActivity`) and takes `--es engine platform`.

Test PDF (public domain, git-ignored under corpus/pdf): the corpus's Moby-Dick EPUB (corpus/gutenberg) spine bodies
concatenated into one HTML, converted with LibreOffice (`soffice --convert-to odt`, then `pdf:writer_pdf_Export` with
`ExportBookmarks=true`). That gives 374 Letter pages, 1.25 M chars and an outline of 147 entries.
