package com.aurora.agent.service;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Touches and keys sent straight to one display from the bridge process (shell user, which holds INJECT_EVENTS). The `input`
 * command does the same, but it starts a new Java VM for every tap (half a second or more on an older phone), so the live
 * view felt dead. Here an event costs a Binder call. Everything is reached by reflection (InputManagerGlobal on Android 14 and
 * later, InputManager before; InputEvent.setDisplayId is hidden), so a phone where any of it differs fails with a message and
 * the caller falls back to the `input` command.
 */
final class InputInjector {
    private static final int MODE_ASYNC = 0;
    private static final int MODE_WAIT_FOR_RESULT = 1;

    private static Object manager;
    private static Method inject;
    private static Method setDisplayId;

    private static synchronized void init() throws Exception {
        if (inject != null) return;
        Object m;
        try {
            Class<?> global = Class.forName("android.hardware.input.InputManagerGlobal");
            m = global.getMethod("getInstance").invoke(null);
        } catch (ClassNotFoundException e) {
            Class<?> im = Class.forName("android.hardware.input.InputManager");
            Method get = im.getDeclaredMethod("getInstance");
            get.setAccessible(true);
            m = get.invoke(null);
        }
        Method i = m.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        i.setAccessible(true);
        Method d = InputEvent.class.getMethod("setDisplayId", int.class);
        d.setAccessible(true);
        manager = m;
        setDisplayId = d;
        inject = i;
    }

    private static void send(InputEvent event, int displayId, int mode) throws Exception {
        try {
            setDisplayId.invoke(event, displayId);
            Object ok = inject.invoke(manager, event, mode);
            if (ok instanceof Boolean && !((Boolean) ok)) throw new IllegalStateException("Android didn't accept the input event");
        } catch (InvocationTargetException e) {
            Throwable t = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException(t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    private static MotionEvent motion(long down, int action, float x, float y) {
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 1f, 1f, 0, 1f, 1f, 0, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        return e;
    }

    /**
     * A finger on display [displayId]: down at (x1, y1), moving in a straight line to (x2, y2) over [durationMs], then up. The same
     * point twice is a tap (a short duration) or a long press (a long one).
     */
    static void touch(int displayId, int x1, int y1, int x2, int y2, int durationMs) throws Exception {
        init();
        int duration = Math.max(0, Math.min(10_000, durationMs));
        long down = SystemClock.uptimeMillis();
        MotionEvent e = motion(down, MotionEvent.ACTION_DOWN, x1, y1);
        try { send(e, displayId, MODE_WAIT_FOR_RESULT); } finally { e.recycle(); }
        int steps = Math.max(1, duration / 16);
        boolean moves = x1 != x2 || y1 != y2;
        for (int i = 1; i <= steps && duration > 0; i++) {
            SystemClock.sleep(Math.max(1, duration / steps));
            if (!moves) continue;
            float f = (float) i / steps;
            MotionEvent m = motion(down, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f);
            try { send(m, displayId, MODE_ASYNC); } finally { m.recycle(); }
        }
        MotionEvent up = motion(down, MotionEvent.ACTION_UP, x2, y2);
        try { send(up, displayId, MODE_WAIT_FOR_RESULT); } finally { up.recycle(); }
    }

    /** One key press (down and up) on display [displayId]: 4 is back. */
    static void key(int displayId, int keyCode) throws Exception {
        init();
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        send(down, displayId, MODE_WAIT_FOR_RESULT);
        send(up, displayId, MODE_WAIT_FOR_RESULT);
    }

    private InputInjector() {}
}
