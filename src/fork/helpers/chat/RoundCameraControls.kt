package desu.inugram.helpers.chat

import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.Components.InstantCameraView2
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.VideoMessageZoomDial
import kotlin.math.abs
import kotlin.math.pow

class RoundCameraControls(
    private val host: InstantCameraView2,
    preview: FrameLayout,
) {
    private var pinchAnchor = 0f
    private var pinchEngaged = false
    private var dual = false

    private val exposure: RoundExposureArc? = if (InuConfig.ROUND_RECORDER_EXPOSURE.value) {
        RoundExposureArc(preview.context) { host.inu_setExposure(it) }.also {
            preview.addView(it, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL))
        }
    } else null

    fun onRecording(recording: Boolean) {
        if (!recording) reset() else if (!dual) exposure?.peek()
    }

    fun onSwitchStarted() = reset()

    fun onSwitchCompleted() {
        if (!dual) exposure?.peek()
    }

    fun setShape(radii: FloatArray?) {
        exposure?.setShape(radii)
    }

    fun exposureTouch(event: MotionEvent, dial: VideoMessageZoomDial): Boolean =
        exposure?.handleTouch(event, dial) == true

    fun setDual(on: Boolean) {
        dual = on
        if (on) exposure?.hide() else exposure?.peek()
    }

    fun pinchStart(distance: Float) {
        exposure?.cancelTouch()
        pinchAnchor = distance
        pinchEngaged = false
    }

    fun pinchMove(distance: Float) {
        if (pinchAnchor <= 0f || distance <= 0f) return
        if (!pinchEngaged) {
            if (abs(distance - pinchAnchor) < AndroidUtilities.getPixelsInCM(PINCH_DEAD_CM, false)) return
            pinchEngaged = true
            pinchAnchor = distance
            return
        }
        val factor = (distance / pinchAnchor).pow(PINCH_GAIN)
        pinchAnchor = distance
        host.inu_zoomBy(factor)
    }

    fun pinchEnd() {
        pinchAnchor = 0f
        pinchEngaged = false
    }

    fun release() = reset()

    private fun reset() {
        exposure?.reset()
        host.inu_resetZoom()
    }

    private companion object {
        const val PINCH_DEAD_CM = 0.3f
        const val PINCH_GAIN = 2.2f
    }
}
