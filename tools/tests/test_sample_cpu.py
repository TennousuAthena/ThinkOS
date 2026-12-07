import struct
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from sample_cpu import clock_ticks


class AndroidAuxvTest(unittest.TestCase):
    def test_tick_frequency_comes_from_cat_with_either_android_userspace(self):
        for elf_class, fmt in ((1, '<II'), (2, '<QQ')):
            with self.subTest(elf_class=elf_class):
                vec = b''.join(struct.pack(fmt, *pair) for pair in [(6, 4096), (17, 100), (0, 0)])
                self.assertEqual(clock_ticks(b'\x7fELF' + bytes([elf_class, 1]), vec), 100)

    def test_short_or_inconsistent_auxv_does_not_generate_cpu_statistics(self):
        elf_id = b'\x7fELF\x02\x01'
        for payload in (b'abc', struct.pack('<QQ', 0, 0), struct.pack('<QQ', 17, 100),
                        struct.pack('<QQQQ', 17, 0, 0, 0)):
            with self.subTest(payload=payload), self.assertRaises(ValueError):
                clock_ticks(elf_id, payload)
