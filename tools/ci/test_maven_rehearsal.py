import hashlib
from pathlib import Path
import tempfile
import unittest

from maven_rehearsal import collect, priority, replay


class MirrorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = 'com/netonstream/io/1/io-1.jar'
        self.objects = {self.key: b'payload'}

    def test_dry_run_and_resume(self):
        plan = replay(self.root, self.objects)
        self.assertFalse(list(self.root.iterdir()))
        replay(self.root, self.objects, True)
        inode = (self.root / self.key).stat().st_ino
        self.assertEqual(plan, replay(self.root, self.objects, True))
        self.assertEqual(inode, (self.root / self.key).stat().st_ino)

    def test_preflight_before_writes(self):
        replay(self.root, self.objects, True)
        other = self.key + '.asc'
        with self.assertRaisesRegex(ValueError, 'Immutable'):
            replay(self.root, {other: b'new', self.key: b'changed'}, True)
        self.assertFalse((self.root / other).exists())

    def test_outside_destination(self):
        with self.assertRaisesRegex(ValueError, 'Unsafe'):
            replay(self.root, {'../outside': b'x'}, True)

    def test_six_objects_and_tampered_digest(self):
        replay(self.root, self.objects, True)
        (self.root / (self.key + '.asc')).write_bytes(b'signature')
        evidence = {'files': [{'path': self.key, 'sha256': hashlib.sha256(b'payload').hexdigest()}]}
        self.assertEqual(6, len(collect(self.root, evidence)))
        (self.root / (self.key + '.sha512')).write_text('bad')
        with self.assertRaisesRegex(ValueError, 'Bad digest'):
            collect(self.root, evidence)

    def test_order(self):
        keys = ['com/netonstream/' + name + '/1/a.module'
                for name in ('neton-core-linuxx64', 'neton-core', 'neton', 'neton-bom')]
        self.assertEqual(sorted(reversed(keys), key=priority), keys)

    def test_reject_directory_alias(self):
        (self.root / 'alias').mkdir()
        (self.root / 'com').symlink_to(self.root / 'alias')
        with self.assertRaisesRegex(ValueError, 'Unsafe'):
            replay(self.root, self.objects, True)
