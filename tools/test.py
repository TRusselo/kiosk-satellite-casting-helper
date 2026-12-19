#!/usr/bin/env python3
"""Compile the SDK, the plugin and the tests, then run every *Test class with assertions on."""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_sdk import android_platform

root = Path(__file__).resolve().parents[1]
java_home = os.environ.get('JAVA_HOME')
def tool(name):
    return str(Path(java_home) / 'bin' / name) if java_home else name
sdk_root = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', '/opt/android-sdk')))
platform = str(android_platform(sdk_root))
sources = [*sorted((root / 'sdk/src').rglob('*.java')), *sorted((root / 'src').rglob('*.java')),
           *sorted((root / 'tests').rglob('*.java'))]
tests = sorted(p for p in (root / 'tests').rglob('*Test.java'))
only = sys.argv[1:]

# Kiosk Satellite refuses a package whose number settings lack a range ("No value for min").
import json
manifest = json.loads((root / 'kiosk-satellite-plugin.json').read_text())
bad = [s['key'] for s in manifest['settings'] if s['type'] == 'number' and not all(k in s for k in ('min', 'max'))]
if bad:
    print('FAIL manifest: number settings without min/max: ' + ', '.join(bad))
    sys.exit(1)
print('PASS manifest')
failed = 0
with tempfile.TemporaryDirectory(prefix='casthelper-test-') as out:
    subprocess.run([tool('javac'), '--release', '8', '-encoding', 'UTF-8', '-Xlint:-options', '-cp', platform, '-d', out,
                    *map(str, sources)], check=True)
    for t in tests:
        name = '.'.join(t.relative_to(root / 'tests').with_suffix('').parts)
        if only and t.stem not in only:
            continue
        r = subprocess.run([tool('java'), '-ea', '-cp', os.pathsep.join([out, platform]), name])
        print(('PASS ' if r.returncode == 0 else 'FAIL ') + name, flush=True)
        failed += r.returncode != 0
print(f'{len(tests) if not only else len(only)} test classes, {failed} failed')
sys.exit(1 if failed else 0)
