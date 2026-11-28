package app.fernreader.reader.image

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.fernreader.reader.BookContentServer
import app.fernreader.reader.ShownImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * C-120: the image viewer over the whole reader while [image] is shown. The file is read the way the WebView gets it
 * ([BookContentServer.entryBytes], off the main thread); one that can't be read or decoded closes the viewer at once.
 * Leaving the composition releases every bitmap. The page under it is never touched, so it is where it was on close.
 */
@Composable
fun ImageViewer(image: ShownImage, server: BookContentServer, onClose: () -> Unit) {
    val close by rememberUpdatedState(onClose)
    val context = LocalContext.current
    val view = remember(image) {
        ImageViewerView(context) { close() }.apply { contentDescription = image.alt.ifBlank { null } }
    }
    LaunchedEffect(view) {
        val bytes = withContext(Dispatchers.IO) { runCatching { server.entryBytes(image.sessionId, image.path, ImageSampling.MAX_BYTES) }.getOrNull() }
        if (bytes == null) close() else view.setSource(bytes)
    }
    DisposableEffect(view) { onDispose { view.release() } }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
}
