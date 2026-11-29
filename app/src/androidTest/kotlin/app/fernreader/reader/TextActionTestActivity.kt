package app.fernreader.reader

import android.app.Activity
import android.os.Bundle

/**
 * C-124 (3): a PROCESS_TEXT activity of the test APK (androidTest manifest), so the selection card's More list has an
 * entry on any device. Tests block its launch with an ActivityMonitor and read the intent; it never needs to show.
 */
class TextActionTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
