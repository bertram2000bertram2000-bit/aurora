package com.aurora.agent.service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** One process group per task, bounded output, and cancellation that can race startup. */
public final class ShellTaskRunner {
    public interface GroupKiller { void kill(int groupId); }
    public static final class Result {
        public final int exitCode;
        public final String stdout, stderr;
        public final boolean timedOut, cancelled, truncated;
        Result(int code, String out, String err, boolean timeout, boolean cancel, boolean trunc) {
            exitCode = code; stdout = out; stderr = err;
            timedOut = timeout; cancelled = cancel; truncated = trunc;
        }
    }
    private static final int OUTPUT_LIMIT = 32 * 1024;
    private static final String MARKER = "AURORA_PROCESS_GROUP=";
    private final String[] launcher;
    private final String shell;
    private final GroupKiller killer;
    private final Map<String, Task> active = new ConcurrentHashMap<>();
    private final Set<String> cancelledBeforeStart = ConcurrentHashMap.newKeySet();

    private static final class Task {
        volatile Process process;
        volatile int groupId;
        volatile boolean cancelled;
    }
    private static final class Capture implements Runnable {
        final InputStream input;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final Task task;
        final boolean header;
        final ShellTaskRunner owner;
        volatile boolean truncated;
        Capture(InputStream in, Task t, boolean h, ShellTaskRunner r) {
            input = in; task = t; header = h; owner = r;
        }
        @Override public void run() {
            try (InputStream in = input) {
                if (header) {
                    ByteArrayOutputStream first = new ByteArrayOutputStream();
                    int c;
                    while (first.size() < 128 && (c = in.read()) != -1 && c != '\n') first.write(c);
                    String line = first.toString("UTF-8");
                    if (line.startsWith(MARKER)) {
                        task.groupId = Integer.parseInt(line.substring(MARKER.length()).trim());
                        if (task.cancelled) owner.stop(task);
                    } else {
                        bytes.write(first.toByteArray()); bytes.write('\n');
                    }
                }
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    int keep = Math.min(n, OUTPUT_LIMIT - bytes.size());
                    if (keep > 0) bytes.write(buffer, 0, keep);
                    if (keep < n) truncated = true;
                }
            } catch (Exception ignored) { /* pipes close on cancellation */ }
        }
        synchronized String text() { return new String(bytes.toByteArray(), StandardCharsets.UTF_8); }
    }

    public ShellTaskRunner(String[] sessionLauncher, String shellPath, GroupKiller groupKiller) {
        launcher = sessionLauncher.clone(); shell = shellPath; killer = groupKiller;
    }
    public Result run(String id, String command, String cwd, int seconds) throws Exception {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid task id");
        if (command == null || command.trim().isEmpty() || command.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Command is empty or contains NUL");
        if (command.length() > 128 * 1024) throw new IllegalArgumentException("Command too large");
        Task task = new Task();
        if (active.putIfAbsent(id, task) != null) throw new IllegalArgumentException("Task already running");
        task.cancelled = cancelledBeforeStart.remove(id);
        Capture out = null, err = null;
        Thread outThread = null, errThread = null;
        boolean timeout = false;
        int code = 130;
        try {
            if (task.cancelled) return new Result(130, "", "Cancelled before startup", false, true, false);
            ArrayList<String> argv = new ArrayList<>(Arrays.asList(launcher));
            argv.add(shell); argv.add("-c");
            argv.add("echo " + MARKER + "$$\n" + command);
            ProcessBuilder pb = new ProcessBuilder(argv);
            if (cwd != null && !cwd.trim().isEmpty()) {
                File dir = new File(cwd);
                if (!dir.isAbsolute() || !dir.isDirectory()) throw new IllegalArgumentException("cwd must be an existing absolute folder");
                pb.directory(dir);
            }
            // The service may inherit an app loader environment. Android tools need the system path.
            if (shell.startsWith("/system/")) {
                pb.environment().put("PATH", "/system/bin:/system/xbin:/vendor/bin");
                pb.environment().remove("LD_PRELOAD"); pb.environment().remove("LD_LIBRARY_PATH");
            }
            task.process = pb.start();
            task.process.getOutputStream().close();
            out = new Capture(task.process.getInputStream(), task, true, this);
            err = new Capture(task.process.getErrorStream(), task, false, this);
            outThread = new Thread(out, "aurora-system-stdout"); errThread = new Thread(err, "aurora-system-stderr");
            outThread.setDaemon(true); errThread.setDaemon(true); outThread.start(); errThread.start();
            if (task.cancelled) stop(task);
            if (!task.process.waitFor(Math.max(1, Math.min(seconds, 7200)), TimeUnit.SECONDS)) {
                timeout = true; stop(task);
            }
            // Also clean up ordinary background children when the main shell has finished.
            stop(task);
            task.process.waitFor(2, TimeUnit.SECONDS);
            if (!task.process.isAlive()) code = task.process.exitValue();
            outThread.join(2000); errThread.join(2000);
            return new Result(code, out.text(), err.text(), timeout, task.cancelled, out.truncated || err.truncated);
        } finally {
            stop(task);
            active.remove(id, task);
            if (task.process != null) {
                try { task.process.getInputStream().close(); } catch (Exception ignored) {}
                try { task.process.getErrorStream().close(); } catch (Exception ignored) {}
            }
        }
    }
    public void cancel(String id) {
        Task task = active.get(id);
        if (task == null) {
            if (cancelledBeforeStart.size() < 1000) cancelledBeforeStart.add(id);
        } else { task.cancelled = true; stop(task); }
    }
    public void close() { for (Task task : active.values()) { task.cancelled = true; stop(task); } }
    private void stop(Task task) {
        if (task.groupId > 1) try { killer.kill(task.groupId); } catch (Exception ignored) {}
        if (task.process != null && task.process.isAlive()) task.process.destroyForcibly();
    }
}
