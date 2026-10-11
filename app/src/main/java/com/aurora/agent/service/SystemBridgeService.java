package com.aurora.agent.service;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;

/** Loaded by Shizuku as shell (UID 2000) or root. This is a Binder, not an Android Service. */
public final class SystemBridgeService extends ISystemBridge.Stub {
    private final ShellTaskRunner runner = new ShellTaskRunner(
        new String[]{"/system/bin/toybox", "setsid"}, "/system/bin/sh",
        group -> { try { Os.kill(-group, OsConstants.SIGKILL); } catch (Exception ignored) {} }
    );
    public SystemBridgeService() {}
    @Override public int uid() { return Process.myUid(); }
    @Override public String runCommand(String id, String command, String cwd, int seconds) {
        JSONObject json = new JSONObject();
        try {
            ShellTaskRunner.Result r = runner.run(id, command, cwd, seconds);
            json.put("exit_code", r.exitCode).put("stdout", r.stdout).put("stderr", r.stderr)
                .put("timed_out", r.timedOut).put("cancelled", r.cancelled).put("truncated", r.truncated);
        } catch (Exception e) {
            try { json.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
            catch (Exception ignored) {}
        }
        return json.toString();
    }
    @Override public void cancel(String id) { runner.cancel(id); }
    @Override public byte[] screenshot(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid task id");
        File f = new File("/data/local/tmp", "aurora-shot-" + id + ".png");
        Bitmap original = null, scaled = null;
        try {
            ShellTaskRunner.Result r = runner.run(id, "/system/bin/screencap -p " + f.getAbsolutePath(), null, 20);
            if (r.exitCode != 0 || r.cancelled || r.timedOut) throw new IllegalStateException("Screenshot failed: " + r.stderr);
            original = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (original == null) throw new IllegalStateException("No screenshot image. Protected screens may not be capturable.");
            float factor = Math.min(1f, 1280f / Math.max(original.getWidth(), original.getHeight()));
            scaled = Bitmap.createScaledBitmap(original, Math.max(1, (int)(original.getWidth() * factor)),
                Math.max(1, (int)(original.getHeight() * factor)), true);
            for (int quality = 80; quality >= 20; quality -= 15) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, bytes);
                if (bytes.size() <= 256 * 1024) return bytes.toByteArray();
            }
            throw new IllegalStateException("Screenshot too large for Binder");
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException(e.getMessage(), e); }
        finally {
            if (scaled != null && scaled != original) scaled.recycle();
            if (original != null) original.recycle();
            f.delete();
        }
    }
    /** Open background screens by display number. At most four: each holds a full-size picture in memory. */
    private final java.util.Map<Integer, VirtualDisplayHost> displays = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_DISPLAYS = 4;

    private VirtualDisplayHost host(int id) {
        VirtualDisplayHost h = displays.get(id);
        if (h == null) throw new IllegalStateException("Background screen " + id + " is not open (it closes when the Shizuku bridge restarts).");
        return h;
    }

    private static IllegalStateException wrap(Exception e) {
        return new IllegalStateException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
    }

    @Override public synchronized int displayCreate(int width, int height, int dpi) {
        if (displays.size() >= MAX_DISPLAYS) throw new IllegalStateException("Already " + MAX_DISPLAYS + " background screens open; stop one first.");
        VirtualDisplayHost h = new VirtualDisplayHost();
        try {
            int id = h.create(width, height, dpi);
            displays.put(id, h);
            return id;
        } catch (RuntimeException e) { h.destroy(); throw e; }
        catch (Exception e) { h.destroy(); throw wrap(e); }
    }
    @Override public byte[] displayShotOf(int displayId, int maxEdge) {
        try { return host(displayId).shot(maxEdge); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw wrap(e); }
    }
    @Override public String displayStats(int displayId) {
        try { return host(displayId).stats(); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw wrap(e); }
    }
    /** Empty on success, otherwise why the fast route failed (the app then falls back to the `input` command). */
    @Override public String displayTouch(int displayId, int x1, int y1, int x2, int y2, int durationMs) {
        try { host(displayId); InputInjector.touch(displayId, x1, y1, x2, y2, durationMs); return ""; }
        catch (Exception e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
    }
    @Override public String displayKey(int displayId, int keyCode) {
        try { host(displayId); InputInjector.key(displayId, keyCode); return ""; }
        catch (Exception e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
    }
    @Override public void displayResize(int displayId, int width, int height, int dpi) {
        try { host(displayId).resize(width, height, dpi); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw wrap(e); }
    }
    @Override public String displayList() {
        StringBuilder sb = new StringBuilder("[");
        for (Integer id : displays.keySet()) { if (sb.length() > 1) sb.append(','); sb.append(id); }
        return sb.append(']').toString();
    }
    @Override public synchronized void displayDestroyOne(int displayId) {
        VirtualDisplayHost h = displays.remove(displayId);
        if (h != null) h.destroy();
    }
    @Override public synchronized void displayDestroy() {
        for (VirtualDisplayHost h : displays.values()) h.destroy();
        displays.clear();
    }
    @Override public void destroy() { displayDestroy(); runner.close(); System.exit(0); }
}
