from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, call, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
from media_device import APP, Device


class MutedMediaTest(unittest.TestCase):
    initial = 'volume is 15 in range [0..25]'
    muted = 'volume is 0 in range [0..25]'
    stack = 'MEDIA SESSION SERVICE (dumpsys media_session)\n  Sessions Stack - have 2 sessions:\n'
    playing = stack + 'state=PlaybackState {state=2}\nstate=PlaybackState {state=3}'
    stopped = stack + 'state=PlaybackState {state=1}\nstate=PlaybackState {state=2}'
    set_original = call('media', 'volume', '--stream', 3, '--set', 15)

    def device_with(self, *responses):
        device = Device('fixture')
        device.shell = Mock(side_effect=[self.initial, '', self.muted, '', *responses])
        return device

    def test_stops_all_sessions_before_restoring_even_when_test_raises(self):
        device = self.device_with(self.playing, '', self.stopped, '', self.initial)
        with self.assertRaisesRegex(ValueError, 'test interrupted'):
            with device.muted_media() as original:
                self.assertEqual(original, 15)
                raise ValueError('test interrupted')
        device.shell.assert_has_calls([
            call('media', 'volume', '--stream', 3, '--get'),
            call('media', 'volume', '--stream', 3, '--set', 0),
            call('media', 'volume', '--stream', 3, '--get'),
            call('am', 'broadcast', '-n', APP+'/.DebugReceiver', '--es', 'command', 'media_stop'),
            call('dumpsys', 'media_session'), call('media', 'dispatch', 'stop'),
            call('dumpsys', 'media_session'), self.set_original,
            call('media', 'volume', '--stream', 3, '--get'),
        ])

    def test_session_that_keeps_playing_leaves_device_muted(self):
        device = self.device_with(self.playing, '', self.playing)
        with patch('media_device.time.monotonic', side_effect=[0, 9]):
            with self.assertRaisesRegex(RuntimeError, 'still playing'):
                with device.muted_media():
                    pass
        self.assertNotIn(self.set_original, device.shell.call_args_list)

    def test_unreadable_session_dump_leaves_device_muted(self):
        device = self.device_with('Permission Denial')
        with self.assertRaisesRegex(RuntimeError, 'Cannot verify playback'):
            with device.muted_media():
                pass
        self.assertNotIn(self.set_original, device.shell.call_args_list)
