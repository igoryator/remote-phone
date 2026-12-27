package com.igoryator.remotephone.agent;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.IBinder;
import android.graphics.Rect;
import android.view.Surface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Android 14 (API 34) display inspection and VirtualDisplay mirroring helpers.
 * Prefers DisplayManager.createVirtualDisplay(...) (official Android 14+ shell/root mirroring path)
 * with fallback to SurfaceControl.createDisplay(...).
 */
public final class DisplayHelper {

    public static final class DisplayMetricsInfo {
        public final int width;
        public final int height;
        public final int rotation;
        public final int layerStack;

        public DisplayMetricsInfo(int width, int height, int rotation, int layerStack) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.layerStack = layerStack;
        }
    }

    public static final class MirrorSession {
        private final VirtualDisplay virtualDisplay;
        private final IBinder surfaceControlDisplay;

        private MirrorSession(VirtualDisplay vd, IBinder scDisplay) {
            this.virtualDisplay = vd;
            this.surfaceControlDisplay = scDisplay;
        }

        public boolean canResizeInPlace() {
            return virtualDisplay != null;
        }

        public void resizeAndSetSurface(int width, int height, Surface surface) throws Exception {
            if (virtualDisplay != null) {
                virtualDisplay.resize(width, height, 1);
                virtualDisplay.setSurface(surface);
                return;
            }
            throw new UnsupportedOperationException("SurfaceControl mirror requires recreate");
        }

        public void release() {
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.release();
                } catch (Throwable ignored) {
                }
            }
            if (surfaceControlDisplay != null) {
                try {
                    Class<?> sc = Class.forName("android.view.SurfaceControl");
                    Method destroy = sc.getMethod("destroyDisplay", IBinder.class);
                    destroy.invoke(null, surfaceControlDisplay);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static DisplayMetricsInfo getDisplayInfo(int displayId) {
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            Object info = dmgClass.getMethod("getDisplayInfo", int.class).invoke(dmg, displayId);
            if (info != null) {
                Class<?> infoClass = info.getClass();
                int w = infoClass.getField("logicalWidth").getInt(info);
                int h = infoClass.getField("logicalHeight").getInt(info);
                int rot = infoClass.getField("rotation").getInt(info);
                int layerStack = 0;
                try {
                    layerStack = infoClass.getField("layerStack").getInt(info);
                } catch (Throwable ignored) {
                }
                if (w > 0 && h > 0) {
                    return new DisplayMetricsInfo(w, h, rot, layerStack);
                }
            }
        } catch (Throwable t) {
            System.err.println("[DisplayHelper] getDisplayInfo failed: " + t);
        }
        return new DisplayMetricsInfo(1080, 1920, 0, 0);
    }

    public static MirrorSession createMirror(
            int displayId,
            int displayWidth,
            int displayHeight,
            int layerStack,
            int videoWidth,
            int videoHeight,
            Surface surface
    ) throws Exception {
        // Path 1: Android 14+ DisplayManager.createVirtualDisplay(String, int, int, int, Surface)
        try {
            Method createVd = DisplayManager.class.getMethod(
                    "createVirtualDisplay",
                    String.class, int.class, int.class, int.class, Surface.class
            );
            VirtualDisplay vd = (VirtualDisplay) createVd.invoke(
                    null,
                    "remote-phone",
                    videoWidth,
                    videoHeight,
                    displayId,
                    surface
            );
            if (vd != null) {
                System.err.println("[DisplayHelper] Created DisplayManager VirtualDisplay "
                        + videoWidth + "x" + videoHeight);
                return new MirrorSession(vd, null);
            }
        } catch (Throwable t) {
            System.err.println("[DisplayHelper] DisplayManager.createVirtualDisplay unavailable: " + t);
        }

        // Path 2: SurfaceControl.createDisplay fallback
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Method createDisplay = sc.getMethod("createDisplay", String.class, boolean.class);
        IBinder displayToken = (IBinder) createDisplay.invoke(null, "remote-phone", false);
        Method openTx = sc.getMethod("openTransaction");
        Method closeTx = sc.getMethod("closeTransaction");
        Method setDisplaySurface = sc.getMethod("setDisplaySurface", IBinder.class, Surface.class);
        Method setDisplayProjection = sc.getMethod(
                "setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
        Method setDisplayLayerStack = sc.getMethod("setDisplayLayerStack", IBinder.class, int.class);

        openTx.invoke(null);
        try {
            setDisplaySurface.invoke(null, displayToken, surface);
            setDisplayProjection.invoke(
                    null,
                    displayToken,
                    0,
                    new Rect(0, 0, displayWidth, displayHeight),
                    new Rect(0, 0, videoWidth, videoHeight)
            );
            setDisplayLayerStack.invoke(null, displayToken, layerStack);
        } finally {
            closeTx.invoke(null);
        }
        System.err.println("[DisplayHelper] Created SurfaceControl mirror "
                + videoWidth + "x" + videoHeight);
        return new MirrorSession(null, displayToken);
    }
}
