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
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import org.json.JSONObject;

/**
 * One second, invisible screen that apps can run on while Aurora stays in front. It lives in the Shizuku bridge process (shell
 * user): the display is created there, its picture goes into an ImageReader, and the latest picture is handed back as a JPEG.
 * Apps are started on it with `am start --display N` and driven with `input -d N` from the normal shell route. The bridge keeps
 * several of these at once (one per app being tested).
 *
 * Besides the picture it counts the frames the display produces (a virtual display only composes when something on it
 * changes, so frames per second is how fast the app is drawing) and, for a playtest, says whether the picture is black and how
 * much of it changed since the last check.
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
    private static final long COPY_DELAY_MS = 80;
    /** Side of the tiny grey picture kept for "did anything change" checks. */
    private static final int PROBE = 48;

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
    private int width;
    private int height;
    private int displayId = -1;
    private long createdAt;

    // Frame statistics, written on the reader thread.
    private volatile long frames;
    private volatile long lastFrameAt;
    /** Frame count and time at the previous stats() call, for frames per second since then. */
    private long statsFrames;
    private long statsAt;
    /** Grey levels of the picture at the previous stats() call. */
    private int[] probe;

    synchronized int create(int width, int height, int dpi) throws Exception {
        destroy();
        if (width < 200 || height < 200 || width > 4000 || height > 4000 || dpi < 80 || dpi > 800) {
            throw new IllegalArgumentException("Background screen size must be 200 to 4000 pixels and 80 to 800 dpi");
        }
        try {
            this.width = width;
            this.height = height;
            thread = new HandlerThread("aurora-background-display");
            thread.start();
            handler = new Handler(thread.getLooper());
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(r -> onFrame(), handler);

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
            String name = "aurora-background-" + SystemClock.uptimeMillis();
            for (int flags : attempts) {
                try {
                    display = manager.createVirtualDisplay(name, width, height, dpi, reader.getSurface(), flags);
                    if (display != null) break;
                    why.append("flags ").append(flags).append(": no display returned; ");
                } catch (Exception e) {
                    why.append("flags ").append(flags).append(": ").append(describe(e)).append("; ");
                }
            }
            if (display == null) throw new IllegalStateException("Android refused the background screen (" + why + ")");
            displayId = display.getDisplay().getDisplayId();
            createdAt = SystemClock.uptimeMillis();
            statsAt = createdAt;
            return displayId;
        } catch (Exception e) {
            destroy();
            throw e;
        }
    }

    int id() { return displayId; }

    /**
     * Changes the screen's size in place (the apps on it stay and get a configuration change): used to turn a portrait screen
     * into a landscape one when the app on it runs in landscape, so it fills the screen instead of a strip with black around it.
     */
    synchronized void resize(int newWidth, int newHeight, int dpi) throws Exception {
        if (display == null || handler == null) throw new IllegalStateException("The background screen is not open.");
        if (newWidth < 200 || newHeight < 200 || newWidth > 4000 || newHeight > 4000 || dpi < 80 || dpi > 800) {
            throw new IllegalArgumentException("Background screen size must be 200 to 4000 pixels and 80 to 800 dpi");
        }
        ImageReader next = ImageReader.newInstance(newWidth, newHeight, PixelFormat.RGBA_8888, 3);
        next.setOnImageAvailableListener(r -> onFrame(), handler);
        ImageReader old = reader;
        reader = next;
        width = newWidth;
        height = newHeight;
        display.resize(newWidth, newHeight, dpi);
        display.setSurface(next.getSurface());
        synchronized (frameLock) {
            if (latest != null) { latest.recycle(); latest = null; }
        }
        probe = null;
        if (old != null) { try { old.close(); } catch (Exception ignored) {} }
    }

    /** The newest picture as a JPEG no larger than about 256 KB, its longest side at most [maxEdge] pixels (160 to 1600). */
    byte[] shot(int maxEdge) throws Exception {
        int edge = Math.max(160, Math.min(1600, maxEdge <= 0 ? 1280 : maxEdge));
        Bitmap copy;
        synchronized (frameLock) {
            long end = System.currentTimeMillis() + 3000;
            while (latest == null && System.currentTimeMillis() < end) frameLock.wait(200);
            if (latest == null) throw new IllegalStateException("The background screen has no picture yet. Open an app on it first.");
            copy = latest.copy(Bitmap.Config.ARGB_8888, false);
        }
        Bitmap scaled = null;
        try {
            float factor = Math.min(1f, (float) edge / Math.max(copy.getWidth(), copy.getHeight()));
            scaled = factor < 1f
                ? Bitmap.createScaledBitmap(copy, Math.max(1, (int) (copy.getWidth() * factor)), Math.max(1, (int) (copy.getHeight() * factor)), true)
                : copy;
            // Small previews (the live view in the chat) don't need high quality; pictures for the model do.
            int start = edge <= 480 ? 60 : 80;
            for (int quality = start; quality >= 20; quality -= 15) {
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

    /**
     * What a playtest needs to know about the screen right now, as JSON: size, frames drawn in total and per second since the
     * previous call, how long ago the last frame came, the mean brightness (0-255) and how much of the picture changed since the
     * previous call (0-100 %, -1 on the first call).
     */
    synchronized String stats() throws Exception {
        long now = SystemClock.uptimeMillis();
        long f = frames;
        double seconds = Math.max(0.001, (now - statsAt) / 1000.0);
        double fps = (f - statsFrames) / seconds;
        statsFrames = f;
        statsAt = now;
        JSONObject o = new JSONObject();
        o.put("display", displayId).put("width", width).put("height", height)
            .put("frames", f).put("fps", Math.round(fps * 10) / 10.0)
            .put("window_ms", Math.round(seconds * 1000))
            .put("last_frame_ms_ago", lastFrameAt == 0 ? -1 : now - lastFrameAt)
            .put("open_seconds", (now - createdAt) / 1000);
        int[] grey = null;
        synchronized (frameLock) {
            if (latest != null) grey = probeOf(latest);
        }
        if (grey != null) {
            long sum = 0;
            for (int g : grey) sum += g;
            o.put("brightness", sum / grey.length);
            int changed = -1;
            if (probe != null && probe.length == grey.length) {
                int n = 0;
                for (int i = 0; i < grey.length; i++) if (Math.abs(grey[i] - probe[i]) > 24) n++;
                changed = n * 100 / grey.length;
            }
            o.put("changed_percent", changed);
            int lo = 255, hi = 0;
            for (int g : grey) { lo = Math.min(lo, g); hi = Math.max(hi, g); }
            o.put("contrast", hi - lo);
            // Where the picture has content (anything brighter than near-black), in percent of the width and height. An app
            // drawn as a strip with black around it shows here as full width and a fraction of the height.
            int left = PROBE, right = -1, top = PROBE, bottom = -1;
            for (int y = 0; y < PROBE; y++) {
                for (int x = 0; x < PROBE; x++) {
                    if (grey[y * PROBE + x] > 14) {
                        if (x < left) left = x;
                        if (x > right) right = x;
                        if (y < top) top = y;
                        if (y > bottom) bottom = y;
                    }
                }
            }
            o.put("content_width_percent", right < 0 ? 0 : (right - left + 1) * 100 / PROBE);
            o.put("content_height_percent", bottom < 0 ? 0 : (bottom - top + 1) * 100 / PROBE);
            probe = grey;
        } else {
            o.put("brightness", -1).put("changed_percent", -1).put("contrast", -1)
                .put("content_width_percent", -1).put("content_height_percent", -1);
        }
        return o.toString();
    }

    private static int[] probeOf(Bitmap b) {
        Bitmap small = Bitmap.createScaledBitmap(b, PROBE, PROBE, true);
        int[] px = new int[PROBE * PROBE];
        small.getPixels(px, 0, PROBE, 0, 0, PROBE, PROBE);
        if (small != b) small.recycle();
        int[] grey = new int[px.length];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, bl = c & 0xff;
            grey[i] = (r * 299 + g * 587 + bl * 114) / 1000;
        }
        return grey;
    }

    synchronized void destroy() {
        if (display != null) { try { display.release(); } catch (Exception ignored) {} display = null; }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) {} reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
        synchronized (frameLock) {
            if (latest != null) { latest.recycle(); latest = null; }
            copyScheduled = false;
        }
        probe = null;
        frames = 0;
        lastFrameAt = 0;
        statsFrames = 0;
        displayId = -1;
    }

    /** Every new frame is counted; the picture itself is copied shortly after the last of a burst, not every one. */
    private void onFrame() {
        frames++;
        lastFrameAt = SystemClock.uptimeMillis();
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
