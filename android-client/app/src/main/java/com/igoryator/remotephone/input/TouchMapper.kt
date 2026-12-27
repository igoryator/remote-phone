package com.igoryator.remotephone.input

import android.view.MotionEvent
import android.view.View
import com.igoryator.remotephone.protocol.Protocol

/**
 * Maps multitouch coordinates from the SurfaceView directly to [0..65535] normalized
 * coordinates for the remote display.
 */
object TouchMapper {

    fun toTouchPacket(view: View, event: MotionEvent): ByteArray? {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 1f || h <= 1f) return null

        val actionMasked = event.actionMasked
        val supported = actionMasked == MotionEvent.ACTION_DOWN ||
            actionMasked == MotionEvent.ACTION_UP ||
            actionMasked == MotionEvent.ACTION_MOVE ||
            actionMasked == MotionEvent.ACTION_CANCEL ||
            actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            actionMasked == MotionEvent.ACTION_POINTER_UP
        if (!supported) return null

        val count = event.pointerCount.coerceAtMost(10)
        val pointers = ArrayList<Protocol.TouchPointer>(count)
        for (i in 0 until count) {
            val nx = ((event.getX(i) / w).coerceIn(0f, 1f) * 65535f).toInt()
            val ny = ((event.getY(i) / h).coerceIn(0f, 1f) * 65535f).toInt()
            val pr = (event.getPressure(i).coerceIn(0f, 1f) * 65535f).toInt()
            pointers.add(
                Protocol.TouchPointer(
                    id = event.getPointerId(i),
                    xNorm = nx,
                    yNorm = ny,
                    pressure = pr,
                )
            )
        }
        return Protocol.buildTouch(actionMasked, event.actionIndex, pointers)
    }
}
