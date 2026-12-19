import os
import select
import shutil
import subprocess
import time


class CommitBreakpoint:
    def __init__(self, device):
        self.device = device
        self.debugger = None
        self.port = None
        self.pending = b''

    def wait_for(self, text, seconds=18):
        end = time.monotonic() + seconds
        expected = text.encode()
        while expected not in self.pending:
            remaining = end - time.monotonic()
            if remaining <= 0 or not select.select([self.debugger.stdout], [], [], remaining)[0]:
                raise RuntimeError('Debugger did not reach ' + text)
            data = os.read(self.debugger.stdout.fileno(), 8192)
            if not data:
                raise RuntimeError('Debugger disconnected before ' + text)
            self.pending += data
        self.pending = self.pending.split(expected, 1)[1]

    def arm(self, method):
        pid = self.device.shell('pidof', 'moe.kiwi.thinkos').strip()
        self.port = self.device.adb('forward', 'tcp:0', 'jdwp:' + pid).decode().strip()
        self.debugger = subprocess.Popen([shutil.which('jdb'), '-attach', 'localhost:' + self.port], stdin=subprocess.PIPE,
                                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0)
        self.pending = b''
        self.wait_for('>')
        target = 'moe.kiwi.thinkos.link.LinkTransfers.' + method
        self.debugger.stdin.write(('stop in ' + target + '\n').encode())
        self.wait_for('Set breakpoint ' + target)

    def interrupt(self):
        self.wait_for('Breakpoint hit:')
        self.device.shell('am', 'force-stop', 'moe.kiwi.thinkos')
        self.close()
        self.device.shell('am', 'start', '-W', '-n', 'moe.kiwi.thinkos/.MainActivity')
        time.sleep(3)

    def close(self):
        if self.debugger:
            if self.debugger.poll() is None:
                self.debugger.terminate()
            self.debugger.wait(timeout=5)
            self.debugger.stdin.close()
            self.debugger.stdout.close()
            self.debugger = None
        if self.port:
            self.device.adb('forward', '--remove', 'tcp:' + self.port, check=False)
            self.port = None
