package com.igoryator.remotephone.agent;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * Injects multitouch, key events, and text into Android 14 via InputManagerGlobal.
 */
public final class InputInjector {

    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private final Object inputManager;
    private final Method injectMethod;
    private final KeyCharacterMap keyCharacterMap;
    private long touchDownTime = 0L;

    public InputInjector() throws Exception {
        Object mgr = null;
        Method m = null;
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            mgr = imgClass.getMethod("getInstance").invoke(null);
            m = imgClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            Class<?> imClass = Class.forName("android.hardware.input.InputManager");
            mgr = imClass.getMethod("getInstance").invoke(null);
            m = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        this.inputManager = mgr;
        this.injectMethod = m;
        this.keyCharacterMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
    }

    private void inject(InputEvent event) {
        try {
            injectMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable t) {
            System.err.println("[InputInjector] inject failed: " + t);
        }
    }

    public void injectTouch(
            int actionMasked,
            int actionIndex,
            int pointerCount,
            int[] pointerIds,
            float[] normX,
            float[] normY,
            float[] pressures,
            int displayWidth,
            int displayHeight
    ) {
        if (pointerCount <= 0 || pointerCount > 10) return;

        long now = SystemClock.uptimeMillis();
        if (actionMasked == MotionEvent.ACTION_DOWN) {
            touchDownTime = now;
        } else if (touchDownTime == 0L) {
            touchDownTime = now;
        }

        int fullAction = actionMasked;
        if (actionMasked == MotionEvent.ACTION_POINTER_DOWN
                || actionMasked == MotionEvent.ACTION_POINTER_UP) {
            fullAction = actionMasked | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[pointerCount];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[pointerCount];
        for (int i = 0; i < pointerCount; i++) {
            MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
            p.id = pointerIds[i];
            p.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = p;

            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = normX[i] * displayWidth;
            c.y = normY[i] * displayHeight;
            c.pressure = (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL)
                    ? 0f : Math.max(0.1f, pressures[i]);
            c.size = 1f;
            coords[i] = c;
        }

        MotionEvent event = MotionEvent.obtain(
                touchDownTime,
                now,
                fullAction,
                pointerCount,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
        );
        try {
            inject(event);
        } finally {
            event.recycle();
        }
    }

    public void injectKey(int action, int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        if (action == 2) {
            // CLICK = DOWN + UP (never use future eventTime; PowerManagerService rejects eventTime > uptimeMillis)
            KeyEvent down = new KeyEvent(
                    now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            KeyEvent up = new KeyEvent(
                    now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            inject(down);
            inject(up);
            return;
        }
        int androidAction = (action == 0) ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        KeyEvent ev = new KeyEvent(
                now, now, androidAction, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        inject(ev);
    }

    public void injectText(String text) {
        if (text == null || text.isEmpty()) return;
        KeyEvent[] events = keyCharacterMap.getEvents(text.toCharArray());
        if (events != null) {
            for (KeyEvent ev : events) {
                inject(ev);
            }
        }
    }

    public void performSystemAction(int actionCode) {
        switch (actionCode) {
            case 1: // WAKE
                injectKey(2, KeyEvent.KEYCODE_WAKEUP, 0);
                break;
            case 2: // SLEEP
                injectKey(2, KeyEvent.KEYCODE_SLEEP, 0);
                break;
            case 3: // HOME
                injectKey(2, KeyEvent.KEYCODE_HOME, 0);
                break;
            case 4: // BACK
                injectKey(2, KeyEvent.KEYCODE_BACK, 0);
                break;
            case 5: // RECENTS
                injectKey(2, KeyEvent.KEYCODE_APP_SWITCH, 0);
                break;
            case 6: // NOTIFICATIONS
                try {
                    Runtime.getRuntime().exec(new String[]{"cmd", "statusbar", "expand-notifications"});
                } catch (Throwable ignored) {
                }
                break;
            default:
                break;
        }
    }
}
