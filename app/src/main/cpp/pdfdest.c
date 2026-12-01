// C-132 (5): reads where a PDF link points on its page (its destination's view), which the PDFium binding
// (io.legere:pdfiumandroid 2.0.3) does not expose: it gives a link's page only. PDFium's public functions are looked up
// in the libpdfium.so the binding loaded (dlopen by name finds the loaded library); nothing of PDFium is built here.
// Called on the engine's PDFium thread only (PdfiumEngine), with live document and link handles.
#include <jni.h>
#include <dlfcn.h>
#include <stddef.h>
#include <stdint.h>

typedef void *H;
typedef H (*LinkGetDest)(H doc, H link);
typedef H (*LinkGetAction)(H link);
typedef unsigned long (*ActionGetType)(H action);
typedef H (*ActionGetDest)(H doc, H action);
typedef int (*DestGetPageIndex)(H doc, H dest);
typedef unsigned long (*DestGetView)(H dest, unsigned long *count, float *params);
typedef int (*DestGetLocation)(H dest, int *hasX, int *hasY, int *hasZoom, float *x, float *y, float *zoom);

#define PDFACTION_GOTO 1

static struct {
    int tried;
    LinkGetDest linkGetDest;
    LinkGetAction linkGetAction;
    ActionGetType actionGetType;
    ActionGetDest actionGetDest;
    DestGetPageIndex destGetPageIndex;
    DestGetView destGetView;
    DestGetLocation destGetLocation;
} f;

static int load(void) {
    if (!f.tried) {
        f.tried = 1;
        void *h = dlopen("libpdfium.so", RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen("libpdfium.so", RTLD_NOW);
        if (h) {
            f.linkGetDest = (LinkGetDest) dlsym(h, "FPDFLink_GetDest");
            f.linkGetAction = (LinkGetAction) dlsym(h, "FPDFLink_GetAction");
            f.actionGetType = (ActionGetType) dlsym(h, "FPDFAction_GetType");
            f.actionGetDest = (ActionGetDest) dlsym(h, "FPDFAction_GetDest");
            f.destGetPageIndex = (DestGetPageIndex) dlsym(h, "FPDFDest_GetDestPageIndex");
            f.destGetView = (DestGetView) dlsym(h, "FPDFDest_GetView");
            f.destGetLocation = (DestGetLocation) dlsym(h, "FPDFDest_GetLocationInPage");
        }
    }
    return f.linkGetDest && f.destGetPageIndex && f.destGetView && f.destGetLocation;
}

// Java_app_fernreader_pdf_PdfDests_nativeDest(docFile, link): [docFile] is the binding's document handle
// (PdfDocumentU.mNativeDocPtr), a pointer to its DocumentFile, whose first member is the FPDF_DOCUMENT (pdfiumandroid
// 2.0.3's own natives pass `*docFile` to FPDFLink_GetDest); [link] is an FPDF_LINK of the page. Returns null when the
// link has no destination in the document (a URI, a launch action) or PDFium's functions are missing; else 13 floats:
// page index, view (PDFDEST_VIEW_*), parameter count, four parameters, hasX, hasY, hasZoom, x, y, zoom (XYZ's location;
// PDF user space, origin bottom-left).
JNIEXPORT jfloatArray JNICALL
Java_app_fernreader_pdf_PdfDests_nativeDest(JNIEnv *env, jclass cls, jlong docFile, jlong link) {
    (void) cls;
    if (!docFile || !link || !load()) return NULL;
    H d = *(H *) (intptr_t) docFile;
    if (!d) return NULL;
    H l = (H) (intptr_t) link;
    H dest = f.linkGetDest(d, l);
    if (!dest && f.linkGetAction && f.actionGetType && f.actionGetDest) {
        H action = f.linkGetAction(l);
        if (action && f.actionGetType(action) == PDFACTION_GOTO) dest = f.actionGetDest(d, action);
    }
    if (!dest) return NULL;
    float out[13] = {0};
    out[0] = (float) f.destGetPageIndex(d, dest);
    unsigned long n = 0;
    float params[4] = {0};
    out[1] = (float) f.destGetView(dest, &n, params);
    if (n > 4) n = 4;
    out[2] = (float) n;
    for (unsigned long i = 0; i < n; i++) out[3 + i] = params[i];
    int hasX = 0, hasY = 0, hasZoom = 0;
    float x = 0, y = 0, zoom = 0;
    if (f.destGetLocation(dest, &hasX, &hasY, &hasZoom, &x, &y, &zoom)) {
        out[7] = (float) hasX; out[8] = (float) hasY; out[9] = (float) hasZoom;
        out[10] = x; out[11] = y; out[12] = zoom;
    }
    jfloatArray a = (*env)->NewFloatArray(env, 13);
    if (a) (*env)->SetFloatArrayRegion(env, a, 0, 13, out);
    return a;
}
