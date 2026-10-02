package com.aurora.agent.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Host regressions: real shells, pipes and child processes; no Android/mock implementation. */
public final class ShellTaskRunnerTest {
    private static int passed;
    private static final ShellTaskRunner runner = new ShellTaskRunner(
        new String[]{"setsid"}, "/bin/sh", group -> {
            try { new ProcessBuilder("kill", "-KILL", "--", "-" + group).start().waitFor(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
    private static void check(boolean yes, String name) {
        if (!yes) throw new AssertionError(name);
        passed++; System.out.println("PASS " + name);
    }
    public static void main(String[] args) throws Exception {
        ShellTaskRunner.Result r = runner.run("streams", "printf 'hello'; printf 'problem' >&2; exit 7", null, 5);
        check(r.exitCode == 7 && r.stdout.equals("hello") && r.stderr.equals("problem"), "stdout/stderr/exit status and hidden process marker");
        Path dir = Files.createTempDirectory("aurora cwd '");
        r = runner.run("cwd", "pwd", dir.toString(), 5);
        check(r.stdout.trim().equals(dir.toString()), "cwd with spaces and apostrophe");
        r = runner.run("flood", "head -c 200000 /dev/zero; head -c 200000 /dev/zero >&2", null, 5);
        check(r.exitCode == 0 && r.truncated && r.stdout.length() == 32768 && r.stderr.length() == 32768,
            "both pipes drained with bounded output");
        runner.cancel("before");
        r = runner.run("before", "touch never.txt", dir.toString(), 5);
        check(r.cancelled && !Files.exists(dir.resolve("never.txt")), "cancellation arriving before startup");
        r = runner.run("timeout", "(sleep 2; touch timedout.txt) & wait", dir.toString(), 1);
        Thread.sleep(1500);
        check(r.timedOut && !Files.exists(dir.resolve("timedout.txt")), "timeout kills ordinary descendants");
        CompletableFuture<ShellTaskRunner.Result> future = CompletableFuture.supplyAsync(() -> {
            try { return runner.run("stop", "(sleep 2; touch stopped.txt) & wait", dir.toString(), 10); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Thread.sleep(200); runner.cancel("stop");
        r = future.get(3, TimeUnit.SECONDS);
        Thread.sleep(2000);
        check(r.cancelled && !Files.exists(dir.resolve("stopped.txt")), "Stop kills active process group");
        r = runner.run("child", "(sleep 2; touch background.txt) &", dir.toString(), 5);
        Thread.sleep(2200);
        check(r.exitCode == 0 && !Files.exists(dir.resolve("background.txt")), "background children cleaned up on shell exit");
        boolean rejected = false;
        try { runner.run("bad", "echo x", "relative/path", 5); } catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, "invalid working directory rejected before launch");
        r = runner.run("bad", "printf ok", null, 5);
        check(r.stdout.equals("ok"), "failed startup removes registry entry");
        rejected = false;
        try { runner.run("nul", "echo\0x", null, 5); } catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, "NUL command rejected");
        runner.close(); Files.deleteIfExists(dir);
        System.out.println(passed + " backend regressions passed");
    }
}
