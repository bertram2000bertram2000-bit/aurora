package com.aurora.agent.service;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * A second, invisible screen that apps can run on while Aurora stays in front. It lives in the Shizuku bridge process (shell
 * user): the display is created there, its picture goes into an ImageReader, and the latest picture is handed back as a JPEG.
 * Apps are started on it with `am start --display N` and driven with `input -d N` from the normal shell route.
 *
 * Creating the display from the shell user needs a Context whose package is com.android.shell (Android checks that the package
 * belongs to the calling user), and DisplayManager's hidden constructor; both are reached by reflection, so a phone where
 * either is different fails with a message instead of breaking the build.
 */
final class VirtualDisplayHost {
    private static final String SHELL_PACKAGE = "com.android.shell";
    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* values; the hidden ones are written as numbers.
    private static final int PUBLIC = 1;
    private static final int OWN_CONTENT_ONLY = 1 << 3;
    private static final int SUPPORTS_TOUCH = 1 << 6;
    private static final int DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int TRUSTED = 1 << 10;
    private static final int OWN_DISPLAY_GROUP = 1 << 11;
    private static final int ALWAYS_UNLOCKED = 1 << 12;
    private static final int OWN_FOCUS = 1 << 14;
    private static final long COPY_DELAY_MS = 120;

    /** Reports com.android.shell as its package, so Android accepts the shell user as the display's owner. */
    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return SHELL_PACKAGE; }
        public String getOpPackageName() { return SHELL_PACKAGE; }
        @Override public Context getApplicationContext() { return this; }
    }

    private final Object frameLock = new Object();
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private Bitmap latest;
    private boolean copyScheduled;

    synchronized int create(int width, int height, int dpi) throws Exception {
        destroy();
        if (width < 200 || height < 200 || width > 4000 || height > 4000 || dpi < 80 || dpi > 800) {
            throw new IllegalArgumentException("Background screen size must be 200 to 4000 pixels and 80 to 800 dpi");
        }
        try {
            thread = new HandlerThread("aurora-background-display");
            thread.start();
            handler = new Handler(thread.getLooper());
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(r -> scheduleCopy(), handler);

            Context shell = new ShellContext(systemContext());
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager manager = ctor.newInstance(shell);

            int base = PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL;
            int[] attempts = {
                base | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | OWN_FOCUS,
                base | TRUSTED,
                base,
            };
            StringBuilder why = new StringBuilder();
            for (int flags : attempts) {
                try {
                    display = manager.createVirtualDisplay("aurora-background", width, height, dpi, reader.getSurface(), flags);
                    if (display != null) break;
                    why.append("flags ").append(flags).append(": no display returned; ");
                } catch (Exception e) {
                    why.append("flags ").append(flags).append(": ").append(describe(e)).append("; ");
                }
            }
            if (display == null) throw new IllegalStateException("Android refused the background screen (" + why + ")");
            return display.getDisplay().getDisplayId();
        } catch (Exception e) {
            destroy();
            throw e;
        }
    }

    /** The newest picture of the display as a JPEG no larger than about 256 KB. */
    byte[] shot() throws Exception {
        Bitmap copy;
        synchronized (frameLock) {
            long end = System.currentTimeMillis() + 3000;
            while (latest == null && System.currentTimeMillis() < end) frameLock.wait(200);
            if (latest == null) throw new IllegalStateException("The background screen has no picture yet. Open an app on it first.");
            copy = latest.copy(Bitmap.Config.ARGB_8888, false);
        }
        Bitmap scaled = null;
        try {
            float factor = Math.min(1f, 1280f / Math.max(copy.getWidth(), copy.getHeight()));
            scaled = factor < 1f
                ? Bitmap.createScaledBitmap(copy, Math.max(1, (int) (copy.getWidth() * factor)), Math.max(1, (int) (copy.getHeight() * factor)), true)
                : copy;
            for (int quality = 80; quality >= 20; quality -= 15) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, bytes);
                if (bytes.size() <= 256 * 1024) return bytes.toByteArray();
            }
            throw new IllegalStateException("Background screen picture too large for Binder");
        } finally {
            if (scaled != null && scaled != copy) scaled.recycle();
            copy.recycle();
        }
    }

    synchronized void destroy() {
        if (display != null) { try { display.release(); } catch (Exception ignored) {} display = null; }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) {} reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
        synchronized (frameLock) {
            if (latest != null) { latest.recycle(); latest = null; }
            copyScheduled = false;
        }
    }

    /** Frames arrive up to 60 times a second; copy the newest one shortly after the last, not every one. */
    private void scheduleCopy() {
        Handler h = handler;
        if (h == null) return;
        synchronized (frameLock) {
            if (copyScheduled) return;
            copyScheduled = true;
        }
        h.postDelayed(this::copyLatest, COPY_DELAY_MS);
    }

    private void copyLatest() {
        ImageReader r = reader;
        synchronized (frameLock) { copyScheduled = false; }
        if (r == null) return;
        Image image = null;
        try {
            image = r.acquireLatestImage();
            if (image == null) return;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowWidth = plane.getRowStride() / pixelStride;
            Bitmap full = Bitmap.createBitmap(rowWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buffer);
            Bitmap picture = rowWidth == image.getWidth() ? full : Bitmap.createBitmap(full, 0, 0, image.getWidth(), image.getHeight());
            if (picture != full) full.recycle();
            synchronized (frameLock) {
                if (latest != null) latest.recycle();
                latest = picture;
                frameLock.notifyAll();
            }
        } catch (Exception ignored) {
        } finally {
            if (image != null) image.close();
        }
    }

    /** The system context of a bare ActivityThread, the way command-line tools that run as the shell user get one. */
    private static Context systemContext() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        Object thread = null;
        try {
            Method current = threadClass.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            thread = current.invoke(null);
        } catch (Exception ignored) {}
        if (thread == null) {
            Constructor<?> ctor = threadClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            thread = ctor.newInstance();
            Field sCurrent = threadClass.getDeclaredField("sCurrentActivityThread");
            sCurrent.setAccessible(true);
            sCurrent.set(null, thread);
            Field system = threadClass.getDeclaredField("mSystemThread");
            system.setAccessible(true);
            system.setBoolean(thread, true);
        }
        Method getSystemContext = threadClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }

    private static String describe(Throwable e) {
        Throwable t = e;
        while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : " " + m);
    }
}
