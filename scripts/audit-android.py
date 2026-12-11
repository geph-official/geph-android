#!/usr/bin/env python3
"""Audit the resolved shipping Android graphs; report narrowly reviewed exceptions."""
import argparse
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1] / 'geph5'
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--cargo-audit', default='cargo-audit')
args = parser.parse_args()
result = subprocess.run([args.cargo_audit, 'audit', '--json'], cwd=ROOT, capture_output=True, text=True)
try:
    report = json.loads(result.stdout)
except ValueError:
    raise SystemExit(result.stderr or 'cargo-audit did not return JSON')
if 'vulnerabilities' not in report or report.get('error'):
    raise SystemExit('Advisory check failed: ' + result.stdout)
failed = False
for target in ['aarch64-linux-android', 'armv7-linux-androideabi']:
    tree = subprocess.check_output(['cargo', 'tree', '--locked', '--offline', '-p', 'geph5-client',
        '--features', 'aws_lambda', '--target', target, '--prefix', 'none', '--format', '{p}'], cwd=ROOT, text=True)
    packages = set(re.findall(r'^(\S+) v([^\s]+)', tree, re.M))
    print(target)
    for finding in report['vulnerabilities']['list']:
        package = finding['package']
        if (package['name'], package['version']) not in packages:
            continue
        advisory = finding['advisory']['id']
        reason = None
        if (advisory, package['name'], package['version']) == ('RUSTSEC-2023-0071', 'rsa', '0.8.2'):
            reason = 'Android uses public-key blinding/unblinding/verification; no RSA private-key service. Re-review if client crypto operations change.'
        if (advisory, package['name'], package['version']) == ('RUSTSEC-2024-0363', 'sqlx', '0.7.4') and not any(n in {'sqlx-postgres','sqlx-mysql'} for n, _ in packages):
            reason = 'Android only enables local SQLite; affected database wire protocol is absent.'
        if reason:
            print(f'  REVIEWED {advisory} {package["name"]} {package["version"]}: {reason}')
        else:
            failed = True
            print(f'  FAIL {advisory} {package["name"]} {package["version"]}: {finding["advisory"]["title"]}')
raise SystemExit(1 if failed else 0)
