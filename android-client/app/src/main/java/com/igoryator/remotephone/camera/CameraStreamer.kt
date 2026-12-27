package com.igoryator.remotephone.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import java.io.ByteArrayOutputStream

/**
 * On-demand Camera2 streamer for both Rear (facing=0) and Front (facing=1) cameras.
 * Captures 1280x720 YUV_420_888 at up to 30 fps, converts to NV21 -> baseline JPEG,
 * and forwards frames over CH_CAMERA_UP directly into Pi v4l2loopback (/dev/video50 or /dev/video51).
 */
class CameraStreamer(
    private val context: Context,
    private val onJpegFrame: (facing: Int, width: Int, height: Int, ptsUs: Long, jpeg: ByteArray) -> Unit,
) {
    companion object {
        private const val TAG = "CameraStreamer"
        private const val JPEG_QUALITY = 72
    }

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    @Volatile
    var activeFacing: Int = -1
        private set

    private var nv21Scratch: ByteArray? = null
    private val jpegOut = ByteArrayOutputStream(96 * 1024)
    private var lastFrameMs = 0L
    private var framesSent = 0L
    private var lastStatLogMs = 0L

    @SuppressLint("MissingPermission")
    fun startCamera(facing: Int, width: Int = 1280, height: Int = 720, fps: Int = 30) {
        synchronized(lock) {
            if (activeFacing == facing && cameraDevice != null) {
                return
            }
            stopCameraLocked()

            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetLens = if (facing == 1) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            val camId = findCameraId(cm, targetLens)
            if (camId == null) {
                Log.e(TAG, "No camera found for facing=$facing")
                return
            }

            val ht = HandlerThread("CameraStreamer").apply { start() }
            val h = Handler(ht.looper)
            thread = ht
            handler = h
            activeFacing = facing

            val minFrameGapMs = (1000L / fps.coerceIn(10, 30)) - 2L
            val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastFrameMs < minFrameGapMs) return@setOnImageAvailableListener
                    lastFrameMs = now

                    val jpeg = encodeYuvToJpeg(img)
                    if (jpeg != null && jpeg.isNotEmpty()) {
                        val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                        onJpegFrame(facing, img.width, img.height, ptsUs, jpeg)
                        framesSent++
                        if (framesSent == 1L || now - lastStatLogMs >= 5000L) {
                            lastStatLogMs = now
                            Log.i(TAG, "Camera frames sent: total=$framesSent facing=$facing ${img.width}x${img.height} jpeg=${jpeg.size}B")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Frame encode error: ${t.message}")
                } finally {
                    img.close()
                }
            }, h)
            imageReader = reader

            try {
                cm.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (activeFacing != facing) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            startSessionLocked(camera, reader, fps, h)
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera disconnected (facing=$facing)")
                        synchronized(lock) {
                            if (cameraDevice === camera) {
                                stopCameraLocked()
                            } else {
                                camera.close()
                            }
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera error=$error (facing=$facing)")
                        synchronized(lock) {
                            if (cameraDevice === camera) {
                                stopCameraLocked()
                            } else {
                                camera.close()
                            }
                        }
                    }
                }, h)
                Log.i(TAG, "Opening camera id=$camId (facing=$facing, ${width}x${height}@${fps}fps)")
            } catch (t: Throwable) {
                Log.e(TAG, "openCamera failed: ${t.message}", t)
                stopCameraLocked()
            }
        }
    }

    fun stopCamera() {
        synchronized(lock) {
            stopCameraLocked()
        }
    }

    private fun startSessionLocked(
        camera: CameraDevice,
        reader: ImageReader,
        fps: Int,
        h: Handler,
    ) {
        try {
            val surface = reader.surface
            @Suppress("DEPRECATION")
            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    synchronized(lock) {
                        if (cameraDevice !== camera) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, fps.coerceIn(15, 30)))
                            }
                            session.setRepeatingRequest(req.build(), null, h)
                            Log.i(TAG, "Camera streaming started (facing=$activeFacing)")
                        } catch (t: Throwable) {
                            Log.e(TAG, "setRepeatingRequest failed: ${t.message}", t)
                        }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "Camera capture session configure failed")
                }
            }, h)
        } catch (t: Throwable) {
            Log.e(TAG, "createCaptureSession failed: ${t.message}", t)
        }
    }

    private fun stopCameraLocked() {
        activeFacing = -1
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun findCameraId(cm: CameraManager, desiredLens: Int): String? {
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == desiredLens) {
                return id
            }
        }
        return cm.cameraIdList.firstOrNull()
    }

    private fun encodeYuvToJpeg(image: Image): ByteArray? {
        val w = image.width
        val h = image.height
        val nv21Size = w * h * 3 / 2
        var nv21 = nv21Scratch
        if (nv21 == null || nv21.size != nv21Size) {
            nv21 = ByteArray(nv21Size)
            nv21Scratch = nv21
        }

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        var dst = 0
        if (yPixStride == 1 && yRowStride == w) {
            yBuf.position(0)
            yBuf.get(nv21, 0, w * h)
            dst = w * h
        } else {
            for (row in 0 until h) {
                val rowOff = row * yRowStride
                if (yPixStride == 1) {
                    yBuf.position(rowOff)
                    yBuf.get(nv21, dst, w)
                    dst += w
                } else {
                    for (col in 0 until w) {
                        nv21[dst++] = yBuf.get(rowOff + col * yPixStride)
                    }
                }
            }
        }

        val uvRowStride = vPlane.rowStride
        val uvPixStride = vPlane.pixelStride
        val halfH = h / 2
        val halfW = w / 2
        for (row in 0 until halfH) {
            val rowOff = row * uvRowStride
            for (col in 0 until halfW) {
                val off = rowOff + col * uvPixStride
                nv21[dst++] = vBuf.get(off)
                nv21[dst++] = uBuf.get(off)
            }
        }

        jpegOut.reset()
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        if (!yuvImage.compressToJpeg(Rect(0, 0, w, h), JPEG_QUALITY, jpegOut)) {
            return null
        }
        return jpegOut.toByteArray()
    }
}
