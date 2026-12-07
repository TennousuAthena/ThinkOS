"""Exercise the Magisk ABI gate and the Sparrow branches before any device write."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SYSTEM = Path(__file__).resolve().parents[1]
ARM32 = 'armeabi-v7a'
SPARROW = {
    'ro.build.version.sdk': '27',
    'ro.build.version.incremental': 'SPARROWPRC_USRD_S00147_1809060125_Q_',
    'ro.product.device': 'msm8953_64',
    'ro.product.board': 'msm8953',
    'ro.board.platform': 'msm8953',
    'ro.product.cpu.abi': 'arm64-v8a',
    'ro.product.cpu.abilist32': ARM32 + ',armeabi',
}


class ModuleTarget(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='module-target-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.module = self.root / 'module'
        self.module.mkdir()
        shutil.copyfile(SYSTEM / 'module-target.sh', self.module / 'module-target.sh')
        self.props = self.root / 'props'
        self.props.mkdir()
        (self.props / 'ro.serialno').write_text('test-spare')
        for key, value in SPARROW.items():
            (self.props / key).write_text(value)
        self.tool('reboot', 'exit 99')  # Existence check only; this fake must never be executed.
        self.tool('getprop', 'cat "$PROPS/$1"')
        self.env = dict(os.environ, PROPS=str(self.props), MODPATH=str(self.module), ARCH='arm64', API='27',
                        PATH=str(self.root) + os.pathsep + os.environ['PATH'])
        self.adb = self.root / 'adb'
        self.rail = self.root / 'soc/qpnp-vadc-6/vph_pwr'
        self.rail.parent.mkdir(parents=True)
        self.rail.write_text('Result:4043382 Raw:964b')

    def tool(self, name, body):
        path = self.root / name
        path.write_text('#!/bin/sh\n' + body + '\n')
        path.chmod(0o755)

    def shell(self, text, **env):
        return subprocess.run(['sh', '-c', text], env={**self.env, **env}, capture_output=True, text=True, timeout=5)

    def target(self, **env):
        return self.shell('. "$MODPATH/module-target.sh" && thinkos_module_target "$ARCH" "$API"', **env)

    def install(self, module, **env):
        script = (SYSTEM / ('thinkos-' + module) / 'customize.sh').read_text()
        script = script.replace('/data/adb', str(self.adb)).replace('/sys/devices/soc', str(self.root / 'soc'))
        script = script.replace('/system/bin/reboot', str(self.root / 'reboot'))
        script = script.replace('/sbin/magisk', str(self.root / 'magisk'))
        source = self.root / 'customize.sh'
        source.write_text(script)
        return self.shell('abort() { echo "$*"; exit 1; }; ui_print() { echo "$*"; }; '
                          'set_perm() { if [ -e "$1" ]; then chmod "$4" "$1"; fi; }; set_perm_recursive() { :; }; . "$SOURCE"',
                          SOURCE=str(source), **env)

    def test_original_arm_and_only_the_recognized_arm64_properties(self):
        self.assertEqual(self.target(ARCH='arm').stdout.strip(), 'arm')
        self.assertEqual(self.target().stdout.strip(), 'sparrowprc')
        for key, actual in SPARROW.items():
            with self.subTest(key=key):
                (self.props / key).write_text('unknown')
                self.assertNotEqual(self.target().returncode, 0)
                (self.props / key).write_text(actual)
        for env in ({'ARCH': 'x64'}, {'API': '28'}):
            self.assertNotEqual(self.target(**env).returncode, 0)

    def test_each_module_rejects_other_arm64_firmware(self):
        (self.props / 'ro.build.version.incremental').write_text(SPARROW['ro.build.version.incremental'] + 'new')
        for name in ('cast', 'shell', 'power', 'updater'):
            with self.subTest(name=name):
                self.assertNotEqual(self.install(name).returncode, 0)
        self.assertFalse(self.adb.exists())

    def test_shell_and_cast_install_on_verified_firmware_with_wifi_offline(self):
        self.assertEqual(self.install('shell').returncode, 0)
        self.assertEqual(self.install('cast').returncode, 0)

    def test_uncalibrated_power_starts_only_in_manual_mode(self):
        self.assertEqual(self.install('power').returncode, 0)
        start = self.module / 'post-fs-data.sh'
        start.write_text((SYSTEM / 'thinkos-power/post-fs-data.sh').read_text().replace(
            '/data/adb/thinkos-power', str(self.root / 'power-config')))
        binary = self.module / 'bin/powerd'
        binary.parent.mkdir()
        binary.write_text('#!/bin/sh\nprintf "%s" "$*" > "$MODPATH/power-args"\nexit 3\n')
        binary.chmod(0o755)
        result = subprocess.run(['sh', str(start)], env=self.env, capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0)
        self.assertEqual((self.module / 'power-args').read_text(), '--manual-only')
        self.rail.unlink()
        self.assertEqual(self.install('power').returncode, 0)
        (self.root / 'reboot').unlink()
        self.assertNotEqual(self.install('power').returncode, 0)

    def test_updater_never_installs_boot_guards_or_overrides_an_existing_guard(self):
        self.assertEqual(self.install('updater').returncode, 0)
        self.assertFalse(self.adb.exists())
        for marker in ('thinkos/transaction', 'thinkos/guard', 'post-fs-data.d/thinkos-guard.sh', 'service.d/thinkos-guard.sh'):
            path = self.adb / marker
            path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            path.symlink_to(self.root / 'missing')
            self.assertNotEqual(self.install('updater').returncode, 0)
            self.assertTrue(path.is_symlink())
            path.unlink()

    def test_explicit_spare_installer_checks_identity_magisk_and_seed_readback(self):
        import stat
        self.tool('stat', """exec python3 -c 'import os,sys; print("0:%o" % (os.stat(sys.argv[1]).st_mode & 511))' "$3" """)
        (self.module / 'qualify-spare').write_text('other-unit')
        self.assertNotEqual(self.install('updater', BOOTMODE='true').returncode, 0)
        (self.module / 'qualify-spare').write_text('test-spare')
        self.tool('magisk', 'if [ "$1" = -V ]; then echo 27000; else echo unavailable; fi')
        self.assertNotEqual(self.install('updater', BOOTMODE='true').returncode, 0)
        self.assertFalse(self.adb.exists())
        self.tool('magisk', 'if [ "$1" = -V ]; then echo 27000; else echo alive=1; fi')
        candidate = self.module / 'bin/updaterd'
        candidate.parent.mkdir()
        candidate.write_text('#!/bin/sh\n[ "$1" = --check-spare-keys ]\n')
        candidate.chmod(0o755)
        shutil.copytree(SYSTEM / 'thinkos-updater/guard', self.module / 'guard')
        (self.module / 'guard/policy').write_text('test policy')
        installed = self.install('updater', BOOTMODE='true')
        self.assertEqual(installed.returncode, 0, installed.stdout + installed.stderr)
        enrolled = self.adb / 'thinkos/sparrow-spare'
        self.assertEqual(enrolled.read_text(), 'test-spare')
        self.assertEqual(stat.S_IMODE(enrolled.stat().st_mode), 0o600)
        self.assertFalse(enrolled.with_suffix('.pending').exists())
        self.assertTrue((self.adb / 'post-fs-data.d/thinkos-guard.sh').is_file())
        self.assertTrue((self.adb / 'service.d/thinkos-guard.sh').is_file())
        (self.module / 'qualify-spare').unlink()
        self.assertEqual(self.install('updater', BOOTMODE='true').returncode, 0)



if __name__ == '__main__':
    unittest.main()
