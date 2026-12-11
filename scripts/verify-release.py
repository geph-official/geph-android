#!/usr/bin/env python3
"""Verify a release against a trusted previous APK; emit a provenance JSON record."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]

def run(*args):
    return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT).strip()

def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()

def fingerprints(tool, apk):
    result = run(str(tool), 'verify', '--verbose', '--print-certs', str(apk))
    if re.search(r'Signer #\d+ certificate DN:.*(?:Android Debug|CN=debug)', result, re.I):
        raise ValueError('Debug signing certificate rejected')
    found = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)', result)
    if not found:
        raise ValueError('No verified signer found')
    return sorted(x.lower() for x in found)

def verify(apk, trusted, sdk):
    versions = sorted((sdk / 'build-tools').iterdir(), key=lambda p: tuple(int(x) for x in re.findall(r'\d+', p.name)))
    tools = versions[-1]
    signers = fingerprints(tools / 'apksigner', apk)
    if signers != fingerprints(tools / 'apksigner', trusted):
        raise ValueError('Signing certificate differs from the trusted production APK')
    badging = run(str(tools / 'aapt'), 'dump', 'badging', str(apk))
    if 'application-debuggable' in badging or "package: name='io.geph.android'" not in badging:
        raise ValueError('Expected a non-debuggable io.geph.android release')
    manifest = run(str(tools / 'aapt'), 'dump', 'xmltree', str(apk), 'AndroidManifest.xml')
    if not re.search(r'android:allowBackup[^\n]*\(type 0x12\)0x0\b', manifest):
        raise ValueError('Backup must be disabled')
    if 'android:fullBackupContent' not in manifest or 'android:dataExtractionRules' not in manifest:
        raise ValueError('Missing backup or device-transfer exclusion rules')
    with zipfile.ZipFile(apk) as archive:
        for name in archive.namelist():
            if name.endswith('.dex') and b'Lcom/google/firebase/analytics/' in archive.read(name):
                raise ValueError('Firebase Analytics remains in release DEX')
        for abi in ['arm64-v8a', 'armeabi-v7a']:
            if f'lib/{abi}/libgeph.so' not in archive.namelist():
                raise ValueError(f'Missing engine for {abi}')
    sources = {}
    for name, path in [('android', ROOT), ('ui', ROOT/'gephgui'), ('engine', ROOT/'geph5')]:
        if run('git', '-C', str(path), 'status', '--porcelain', '--untracked-files=normal'):
            raise ValueError(f'{name} source has uncommitted changes; commit reviewed changes before publishing')
        sources[name] = run('git', '-C', str(path), 'rev-parse', 'HEAD')
    return {'apk': str(apk), 'sha256': digest(apk), 'signer_sha256': signers, 'source_commits': sources,
            'ui_lock_sha256': digest(ROOT/'gephgui/package-lock.json'),
            'engine_lock_sha256': digest(ROOT/'geph5/Cargo.lock'),
            'rustc': run('rustc', '--version'), 'node': run('node', '--version'),
            'java': run('java', '-version'), 'android_build_tools': tools.name,
            'ndk': re.search(r'ndkVersion "([^"]+)"', (ROOT/'app/build.gradle').read_text()).group(1)}

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--trusted-apk', required=True, type=Path, help='Previously distributed, trusted production APK for this channel')
    parser.add_argument('--sdk', type=Path, default=Path(os.environ.get('ANDROID_HOME', Path.home()/'Android/Sdk')))
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.apk, args.trusted_apk, args.sdk), indent=2))
    except (ValueError, subprocess.CalledProcessError, OSError) as error:
        parser.exit(1, f'Release verification failed: {error}\n')
