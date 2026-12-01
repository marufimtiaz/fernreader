# C-132 (5): the PDF link-destination shim (pdfdest.c). It links against nothing but the NDK: PDFium's functions are
# looked up at run time in the libpdfium.so the binding (io.legere:pdfiumandroid) ships and has already loaded.
LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := fernpdfdest
LOCAL_SRC_FILES := pdfdest.c
LOCAL_CFLAGS := -Wall -Werror -O2
LOCAL_LDLIBS := -ldl
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)
