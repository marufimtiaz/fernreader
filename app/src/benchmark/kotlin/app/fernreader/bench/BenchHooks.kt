package app.fernreader.bench

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import app.fernreader.reader.controls.BarTrace

/** Benchmark build type only: enable Probe events for the milestone suite. */
object BenchHooks {
    fun install(app: Application) {
        Probe.enabled = true; Probe.ev("app_create")
        // C-119: the time from a tap to the controls' first frame: "touch_up" (the event's own time) and each frame of a bar.
        BarTrace.sink = { name, y, h -> Probe.ev("bar_frame", "$name y=$y h=$h") }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) {
                val cb = a.window.callback
                a.window.callback = object : Window.Callback by cb {
                    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                        if (e.actionMasked == MotionEvent.ACTION_UP) Probe.ev("touch_up", "et=${e.eventTime}")
                        return cb.dispatchTouchEvent(e)
                    }
                }
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
