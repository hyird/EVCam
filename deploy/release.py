"""Build and publish a versioned EVCam APK to the static update site."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BUILD_FILE = ROOT / 'app/build.gradle.kts'
OUTPUT = ROOT / 'app/build/outputs/apk/release'
APK = OUTPUT / 'app-release.apk'
VERSION = re.compile(r'(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)')
DEFAULTS = re.compile(r'^[ \t]*versionCode = (?P<code>[0-9]+)\r?\n[ \t]*versionName = "(?P<name>[^"\r\n]+)"\r?$',
                      re.MULTILINE)
MAX_INT = 2_147_483_647


def version_parts(name, code):
    if not isinstance(name, str) or not VERSION.fullmatch(name) or type(code) is not int or code <= 0:
        raise SystemExit('Invalid versionName or versionCode.')
    parts = tuple(map(int, name.split('.')))
    if max(*parts, code) > MAX_INT:
        raise SystemExit('Version exceeds the Android integer limit.')
    return parts


def next_version(source, latest):
    matches = list(DEFAULTS.finditer(source))
    if len(matches) != 1:
        raise SystemExit('Expected one versionCode/versionName pair in app/build.gradle.kts.')
    current = matches[0]
    code = int(current['code'])
    parts = version_parts(current['name'], code)
    if latest is not None:
        parts = max(parts, version_parts(latest['versionName'], latest['versionCode']))
        code = max(code, latest['versionCode'])
    major, minor, patch = parts
    name, code = f'{major}.{minor}.{patch + 1}', code + 1
    version_parts(name, code)
    updated = (source[:current.start('code')] + str(code) + source[current.end('code'):current.start('name')]
               + name + source[current.end('name'):])
    return name, code, updated


def record_version(path, original, updated):
    with tempfile.TemporaryDirectory(dir=path.parent) as staging:
        pending = Path(staging) / path.name
        pending.write_bytes(updated.encode('utf-8'))
        shutil.copymode(path, pending)
        if path.read_bytes() != original:
            raise SystemExit('Published, but the Gradle file changed. Reconcile it with latest.json before committing.')
        os.replace(pending, path)


def revision():
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT):
        raise SystemExit('Commit all changes before publishing.')
    return subprocess.check_output(['git', 'rev-parse', '--verify', 'HEAD'], cwd=ROOT, text=True).strip()


def metadata(notes):
    data = json.loads((OUTPUT / 'output-metadata.json').read_bytes())
    if (data['applicationId'] != 'io.github.hyird.evcam' or data['variantName'] != 'release'
            or len(data['elements']) != 1):
        raise SystemExit('Expected one EVCam release build.')
    artifact = data['elements'][0]
    name, code = artifact['versionName'], artifact['versionCode']
    version_parts(name, code)
    if artifact['outputFile'] != APK.name:
        raise SystemExit('Invalid release metadata or unsigned APK.')
    digest = hashlib.sha256()
    with APK.open('rb') as stream:
        while chunk := stream.read(256 * 1024):
            digest.update(chunk)
        size = stream.tell()
    if not size:
        raise SystemExit('Empty APK.')
    return dict(versionName=name, versionCode=code, size=size, sha256=digest.hexdigest(), notes=notes)


def remote_command(server, action):
    script = Path(__file__).with_name('publish.py').read_text(encoding='utf-8')
    command = shlex.join(['python3', '-c', script, action])
    return ['ssh', '-T', '-o', 'StrictHostKeyChecking=yes', '--', server, command]


def publish(server, release):
    with subprocess.Popen(remote_command(server, 'publish'), stdin=subprocess.PIPE) as remote:
        with remote.stdin, APK.open('rb') as stream:
            remote.stdin.write(json.dumps(release).encode('ascii') + b'\n')
            shutil.copyfileobj(stream, remote.stdin, 256 * 1024)
        if remote.wait():
            raise SystemExit('Publication failed. Check the server output.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server', default='evcam.a-z.xin', help='OpenSSH destination for the update site')
    parser.add_argument('--notes', help='Release notes for the in-app dialog')
    parser.add_argument('--dry-run', action='store_true', help='Build the next version without publishing or saving it')
    args = parser.parse_args()
    commit = None if args.dry_run else revision()
    original = BUILD_FILE.read_bytes()
    latest = json.loads(subprocess.check_output(remote_command(args.server, 'latest'), stdin=subprocess.DEVNULL))
    name, code, updated = next_version(original.decode('utf-8'), latest)
    print(f'{commit or "Dry run"} -> {args.server}: {name} ({code})', flush=True)
    wrapper = ROOT / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    subprocess.run([str(wrapper), f'-Pevcam.publishVersion={name}+{code}', ':app:assembleRelease'],
                   cwd=ROOT, check=True, stdin=subprocess.DEVNULL)
    notes = args.notes
    if notes is None:
        notes = '' if args.dry_run else input('Release notes: ')
    release = metadata(notes)
    if (release['versionName'], release['versionCode']) != (name, code):
        raise SystemExit('Built APK metadata does not match the proposed version.')
    print(json.dumps(release, ensure_ascii=False, indent=2))
    if args.dry_run:
        return
    if input('Publish this APK and latest.json? [y/N] ').strip().lower() != 'y':
        raise SystemExit('Cancelled.')
    if revision() != commit:
        raise SystemExit('HEAD changed during the build.')
    publish(args.server, release)
    print('Published: https://evcam.a-z.xin/update/latest.json')
    record_version(BUILD_FILE, original, updated)
    print(f'Commit the new version in app/build.gradle.kts: {name} ({code}).')


if __name__ == '__main__':
    main()
