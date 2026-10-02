"""Execute the shipped bridge's capture loop against real processes; no phone needed."""
import pathlib
import subprocess
import time
import unittest

SOURCE = pathlib.Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/com/aurora/agent/service/Termux.kt'
script = SOURCE.read_text().split('internal val SCRIPT = """', 1)[1].split('""".trimIndent()', 1)[0]
module = compile(script, '<Aurora bridge>', 'exec')
ns = {'__name__': 'aurora_bridge_test'}
exec(module, ns)

class CaptureTest(unittest.TestCase):
    def run_command(self, cmd, timeout=10):
        p = subprocess.Popen(['python3', '-c', cmd], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                             start_new_session=True)
        return ns['capture'](p, timeout), p.returncode

    def test_small_and_utf8(self):
        (out, err, cut, timed), code = self.run_command("import sys; print('Grüße 👋'); print('err', file=sys.stderr)")
        self.assertEqual(out.strip(), 'Grüße 👋')
        self.assertEqual(err.strip(), 'err')
        self.assertEqual((cut, timed, code), (False, False, 0))

    def test_large_dual_streams_are_bounded(self):
        (out, err, cut, timed), code = self.run_command("import os; [(os.write(1,b'x'*65536),os.write(2,b'y'*65536)) for _ in range(1024)]")
        self.assertLess(len(out), ns['LIMIT'] + 100)
        self.assertLess(len(err), ns['LIMIT'] + 100)
        self.assertTrue(out.startswith('x') and err.startswith('y'))
        self.assertEqual((cut, timed, code), (True, False, 0))

    def test_timeout(self):
        start = time.monotonic()
        (out, err, cut, timed), code = self.run_command("import time; print('begin',flush=True); time.sleep(20)", 0.3)
        self.assertTrue(timed)
        self.assertIn('begin', out)
        self.assertLess(time.monotonic() - start, 6)

    def test_closed_pipes_running_child(self):
        (_, _, _, timed), _ = self.run_command("import os,time; os.close(1); os.close(2); time.sleep(20)", 0.3)
        self.assertTrue(timed)

if __name__ == '__main__':
    unittest.main()
