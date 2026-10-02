"""Runs the shipped aurora-py helper (text taken from TermuxScripts.kt) against real processes; no phone needed."""
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest

SOURCE = pathlib.Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/com/aurora/agent/service/TermuxScripts.kt'
TEXT = SOURCE.read_text().split('val PYSESSION = """', 1)[1].split('""".trimIndent()', 1)[0].strip('\n') + '\n'


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='aurora-py-test-')
        self.home = os.path.join(self.tmp, 'home')
        os.makedirs(self.home)
        self.script = os.path.join(self.tmp, 'aurora-py.py')
        pathlib.Path(self.script).write_text(TEXT)
        # Termux does not set PYTHONUNBUFFERED, and a CI runner does not either; a development container may. Without it Python
        # block-buffers stdout when it is not a terminal, which is the case the session has to cope with.
        self.env = {k: v for k, v in os.environ.items() if k != 'PYTHONUNBUFFERED'}
        self.env.update(TMPDIR=self.tmp, HOME=self.home, AURORA_PY_IDLE='600')
        self.sessions = set()

    def tearDown(self):
        for name in list(self.sessions) + ['main']:
            self.py(['--stop', '--session', name], timeout=20)
        shutil.rmtree(self.tmp, ignore_errors=True)

    def py(self, args, code=None, timeout=60, env=None, cwd=None):
        cmd = [sys.executable, self.script] + args
        if '--session' in args:
            self.sessions.add(args[args.index('--session') + 1])
        p = subprocess.run(cmd, input=code, capture_output=True, text=True, timeout=timeout,
                           env=env or self.env, cwd=cwd or self.home)
        return p

    def run_code(self, code, *extra, **kw):
        return self.py(list(extra), code=code, **kw)


class SessionTest(Base):
    def test_state_persists_between_calls(self):
        a = self.run_code('x = 41')
        self.assertEqual(a.returncode, 0, a.stderr)
        b = self.run_code('x + 1')
        self.assertEqual(b.stdout, 'Out: 42\n')
        c = self.run_code('import json\nprint(json.dumps({"x": x}))')
        self.assertEqual(c.stdout.strip(), '{"x": 41}')

    def test_every_call_is_the_same_process(self):
        pids = {self.run_code('import os\nprint(os.getpid())').stdout.strip() for _ in range(3)}
        self.assertEqual(len(pids), 1)
        self.assertNotEqual(pids.pop(), '')

    def test_stdout_stderr_and_child_processes_are_captured(self):
        p = self.run_code('import os, sys\nprint("out")\nsys.stderr.write("err\\n")\nstatus = os.system("echo child; echo childerr 1>&2")')
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(p.stdout.split(), ['out', 'child'])
        self.assertEqual(p.stderr.split(), ['err', 'childerr'])

    def test_output_keeps_the_order_it_happened_in(self):
        # print() and a child process (os.system, subprocess) write to the same file; Python's own buffer must not reorder them.
        p = self.run_code('import os, sys\nprint("a")\nos.system("echo b")\nsys.stdout.write("c")\nos.system("echo d")\n'
                          'sys.stderr.write("e")\nos.system("echo f 1>&2")\nprint("g")')
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(p.stdout, 'a\nb\ncd\ng\n')
        self.assertEqual(p.stderr, 'ef\n')

    def test_a_kept_stream_and_later_calls_still_work(self):
        self.run_code('import sys\nkept = sys.stdout\nprint("one")')
        p = self.run_code('kept.write("two\\n")\nimport os\nos.system("echo three")\nprint("four")')
        self.assertEqual(p.stdout, 'two\nthree\nfour\n')
        self.assertEqual(self.run_code('print("five")').stdout, 'five\n')

    def test_subprocess_run_with_capture_returns(self):
        p = self.run_code('import subprocess\nr = subprocess.run(["echo", "hi"], capture_output=True, text=True)\nr.stdout', timeout=20)
        self.assertEqual(p.stdout, "Out: 'hi\\n'\n")

    def test_error_shows_traceback_and_keeps_state(self):
        self.run_code('keep = [1, 2, 3]')
        p = self.run_code('keep.append(4)\n1 / 0')
        self.assertEqual(p.returncode, 1)
        self.assertIn('ZeroDivisionError', p.stderr)
        self.assertIn('<aurora>', p.stderr)
        self.assertNotIn('TermuxScripts', p.stderr)
        self.assertEqual(self.run_code('keep').stdout, 'Out: [1, 2, 3, 4]\n')

    def test_syntax_error_is_reported_once_without_dying(self):
        p = self.run_code('def broken(:\n  pass')
        self.assertEqual(p.returncode, 1)
        self.assertIn('SyntaxError', p.stderr)
        self.assertEqual(self.run_code('1 + 1').stdout, 'Out: 2\n')

    def test_last_expression_is_shown_and_underscore_keeps_it(self):
        p = self.run_code('print("before")\n[i * i for i in range(4)]')
        self.assertEqual(p.stdout, 'before\nOut: [0, 1, 4, 9]\n')
        self.assertEqual(self.run_code('sum(_)').stdout, 'Out: 14\n')

    def test_none_result_is_not_printed(self):
        self.assertEqual(self.run_code('None').stdout, '')

    def test_time_limit_stops_a_busy_loop_and_keeps_the_session(self):
        self.run_code('survivor = "alive"')
        t0 = time.monotonic()
        p = self.run_code('while True:\n    pass', '--timeout', '1')
        took = time.monotonic() - t0
        self.assertEqual(p.returncode, 124)
        self.assertIn('time limit', p.stderr)
        self.assertLess(took, 8)
        self.assertEqual(self.run_code('survivor').stdout, "Out: 'alive'\n")

    def test_time_limit_cannot_be_swallowed_by_except_exception(self):
        p = self.run_code('while True:\n    try:\n        while True:\n            pass\n    except Exception:\n        pass', '--timeout', '1')
        self.assertEqual(p.returncode, 124)

    def test_sleep_is_interrupted_by_the_time_limit(self):
        t0 = time.monotonic()
        p = self.run_code('import time\ntime.sleep(30)', '--timeout', '1')
        self.assertEqual(p.returncode, 124)
        self.assertLess(time.monotonic() - t0, 8)

    def test_system_exit_does_not_kill_the_session(self):
        self.run_code('v = 7')
        p = self.run_code('import sys\nsys.exit(3)')
        self.assertEqual(p.returncode, 1)
        self.assertIn('SystemExit(3)', p.stderr)
        self.assertEqual(self.run_code('v').stdout, 'Out: 7\n')

    def test_reset_forgets_variables_but_keeps_the_process(self):
        pid = self.run_code('import os\nx = 1\nos.getpid()').stdout.split()[-1]
        r = self.py(['--reset'])
        self.assertIn('cleared', r.stdout)
        p = self.run_code('x')
        self.assertEqual(p.returncode, 1)
        self.assertIn('NameError', p.stderr)
        self.assertEqual(self.run_code('import os\nos.getpid()').stdout.split()[-1], pid)

    def test_stop_ends_the_process_and_next_call_starts_fresh(self):
        pid = self.run_code('import os\nx = 1\nos.getpid()').stdout.split()[-1]
        r = self.py(['--stop'])
        self.assertIn('stopped', r.stdout)
        time.sleep(0.3)
        self.assertEqual(self.py(['--status']).stdout.strip(), 'session main is not running')
        p = self.run_code('import os\nos.getpid()')
        self.assertNotEqual(p.stdout.split()[-1], pid)
        self.assertEqual(self.run_code('x').returncode, 1)

    def test_status_reports_names_and_calls(self):
        self.run_code('alpha = 1')
        self.run_code('beta = 2')
        s = json.loads(self.py(['--status']).stdout)
        self.assertEqual(s['calls'], 2)
        self.assertIn('alpha', s['names'])
        self.assertIn('beta', s['names'])
        self.assertEqual(s['version'], 1)
        self.assertGreater(s['pid'], 0)

    def test_status_of_a_session_that_never_ran(self):
        self.assertEqual(self.py(['--status', '--session', 'nothing']).stdout.strip(), 'session nothing is not running')

    def test_named_sessions_are_separate(self):
        self.run_code('who = "one"', '--session', 'one')
        self.run_code('who = "two"', '--session', 'two')
        self.assertEqual(self.run_code('who', '--session', 'one').stdout, "Out: 'one'\n")
        self.assertEqual(self.run_code('who', '--session', 'two').stdout, "Out: 'two'\n")

    def test_invalid_session_names_are_refused(self):
        for bad in ['../x', 'a b', 'a/b', '', 'x' * 33, 'a.b']:
            p = self.run_code('1', '--session', bad)
            self.assertEqual(p.returncode, 2, bad)

    def test_no_code_is_a_usage_error(self):
        self.assertEqual(self.run_code('   \n').returncode, 2)

    def test_dash_c_works(self):
        p = self.py(['-c', 'print("via c")'])
        self.assertEqual(p.stdout, 'via c\n')

    def test_cwd_follows_the_caller(self):
        a = os.path.join(self.tmp, 'a')
        b = os.path.join(self.tmp, 'b')
        os.makedirs(a)
        os.makedirs(b)
        self.assertEqual(self.run_code('import os\nos.getcwd()', cwd=a).stdout.strip(), "Out: '%s'" % os.path.realpath(a))
        self.assertEqual(self.run_code('import os\nos.getcwd()', cwd=b).stdout.strip(), "Out: '%s'" % os.path.realpath(b))
        self.assertEqual(self.run_code('import os\nos.getcwd()', '--cwd', a, cwd=b).stdout.strip(), "Out: '%s'" % os.path.realpath(a))

    def test_unicode_both_ways(self):
        p = self.run_code('s = "Grüße 日本語 🌅"\nprint(s)\nlen(s)')
        self.assertEqual(p.stdout, 'Grüße 日本語 🌅\nOut: 11\n')

    def test_big_output_is_cut_but_the_session_stays_healthy(self):
        p = self.run_code('print("x" * 1000)\nfor i in range(5000):\n    print("line", i, "y" * 100)')
        self.assertEqual(p.returncode, 0, p.stderr[-200:])
        self.assertIn('output truncated', p.stdout)
        self.assertLess(len(p.stdout), 260000)
        self.assertEqual(self.run_code('1').stdout, 'Out: 1\n')

    def test_huge_result_repr_is_cut(self):
        p = self.run_code('"a" * 100000')
        self.assertIn('characters in all', p.stdout)
        self.assertLess(len(p.stdout), 21000)

    def test_slow_import_is_paid_once(self):
        mod = os.path.join(self.tmp, 'slowmod')
        os.makedirs(mod)
        pathlib.Path(mod, 'slowthing.py').write_text('import time\ntime.sleep(1.2)\nVALUE = 5\n')
        first_t0 = time.monotonic()
        a = self.run_code('import sys\nsys.path.insert(0, %r)\nimport slowthing\nslowthing.VALUE' % mod)
        first = time.monotonic() - first_t0
        self.assertEqual(a.stdout, 'Out: 5\n')
        second_t0 = time.monotonic()
        b = self.run_code('import slowthing\nslowthing.VALUE')
        second = time.monotonic() - second_t0
        self.assertEqual(b.stdout, 'Out: 5\n')
        self.assertGreater(first, 1.1)
        self.assertLess(second, 0.9)

    def test_concurrent_callers_take_turns_and_all_succeed(self):
        self.run_code('counter = 0')
        results = []

        def work():
            p = self.run_code('counter += 1\nimport time\ntime.sleep(0.05)\ncounter')
            results.append(p.stdout.strip())

        threads = [threading.Thread(target=work) for _ in range(6)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(sorted(results), sorted('Out: %d' % i for i in range(1, 7)))

    def test_daemon_does_not_hold_the_callers_pipes(self):
        # The first call starts the daemon from inside a pipe. If the daemon kept the pipe's write end, communicate() would hang.
        t0 = time.monotonic()
        p = self.py(['-c', 'print(1)'], timeout=30)
        self.assertEqual(p.returncode, 0)
        self.assertLess(time.monotonic() - t0, 15)

    def test_idle_session_ends_by_itself(self):
        env = dict(self.env, AURORA_PY_IDLE='1')
        self.py(['-c', 'x = 1', '--session', 'idler'], env=env)
        s = json.loads(self.py(['--status', '--session', 'idler'], env=env).stdout)
        self.assertEqual(s['idleLimitSec'], 1)
        time.sleep(2.6)
        self.assertEqual(self.py(['--status', '--session', 'idler'], env=env).stdout.strip(), 'session idler is not running')

    def test_socket_folder_and_socket_are_private(self):
        self.run_code('1')
        d = os.path.join(self.tmp, 'aurora-py-%d' % os.getuid())
        self.assertEqual(oct(os.stat(d).st_mode & 0o777), '0o700')
        self.assertEqual(oct(os.stat(os.path.join(d, 'main.sock')).st_mode & 0o777), '0o600')

    def test_dead_server_left_a_stale_socket_and_is_replaced(self):
        self.run_code('x = 1')
        d = os.path.join(self.tmp, 'aurora-py-%d' % os.getuid())
        pid = int(pathlib.Path(d, 'main.pid').read_text())
        os.kill(pid, 9)
        time.sleep(0.3)
        self.assertTrue(os.path.exists(os.path.join(d, 'main.sock')))
        p = self.run_code('1 + 1')
        self.assertEqual(p.stdout, 'Out: 2\n')

    def test_an_aurora_variable_reaches_the_session(self):
        env = dict(self.env, AURORA_TIER='gentle', AURORA_JOBS='2')
        p = self.py(['-c', 'import os\nprint(os.environ.get("AURORA_TIER"), os.environ.get("AURORA_JOBS"))'], env=env)
        self.assertEqual(p.stdout.strip(), 'gentle 2')

    def test_later_callers_variables_are_not_copied_into_a_running_session(self):
        self.py(['-c', 'x = 1'])  # the session starts here, with this environment
        env = dict(self.env, LATE_SECRET='nope', AURORA_LATE='yes')
        p = self.py(['-c', 'import os\nprint(os.environ.get("LATE_SECRET"), os.environ.get("AURORA_LATE"))'], env=env)
        self.assertEqual(p.stdout.strip(), 'None yes')

    def test_module_namespace_name(self):
        self.assertEqual(self.run_code('__name__').stdout, "Out: '__aurora__'\n")

    def test_functions_and_classes_survive(self):
        self.run_code('def sq(n):\n    return n * n\n\nclass Box:\n    def __init__(self, v):\n        self.v = v')
        self.assertEqual(self.run_code('sq(Box(6).v)').stdout, 'Out: 36\n')


if __name__ == '__main__':
    unittest.main(verbosity=2)
