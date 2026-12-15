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

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'app/build/outputs/apk/release'
APK = OUTPUT / 'app-release.apk'
VERSION = re.compile(r'(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)')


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
    if (artifact['outputFile'] != APK.name or not VERSION.fullmatch(name)
            or any(int(part) > 2147483647 for part in name.split('.')) or code <= 0):
        raise SystemExit('Invalid release metadata or unsigned APK.')
    digest = hashlib.sha256()
    with APK.open('rb') as stream:
        while chunk := stream.read(256 * 1024):
            digest.update(chunk)
        size = stream.tell()
    if not size:
        raise SystemExit('Empty APK.')
    return dict(versionName=name, versionCode=code, size=size, sha256=digest.hexdigest(), notes=notes)


def publish(server, release):
    # Stream the manifest and APK over one SSH session. No permanent server process or credentials.
    script = Path(__file__).with_name('publish.py').read_text(encoding='utf-8')
    command = shlex.join(['python3', '-c', script])
    with subprocess.Popen(['ssh', '-T', '-o', 'StrictHostKeyChecking=yes', '--', server, command],
                          stdin=subprocess.PIPE) as remote:
        with remote.stdin, APK.open('rb') as stream:
            remote.stdin.write(json.dumps(release).encode('ascii') + b'\n')
            shutil.copyfileobj(stream, remote.stdin, 256 * 1024)
        if remote.wait():
            raise SystemExit('Publication failed. Check the server output.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server', default='evcam.a-z.xin', help='OpenSSH destination for the update site')
    parser.add_argument('--notes', help='Release notes for the in-app dialog')
    args = parser.parse_args()
    commit = revision()
    wrapper = ROOT / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    subprocess.run([str(wrapper), ':app:assembleRelease'], cwd=ROOT, check=True)
    notes = args.notes if args.notes is not None else input('Release notes: ')
    release = metadata(notes)
    print(f'{commit} -> {args.server}')
    print(json.dumps(release, ensure_ascii=False, indent=2))
    if input('Publish this APK and latest.json? [y/N] ').strip().lower() != 'y':
        raise SystemExit('Cancelled.')
    if revision() != commit:
        raise SystemExit('HEAD changed during the build.')
    publish(args.server, release)
    print('https://evcam.a-z.xin/update/latest.json')


if __name__ == '__main__':
    main()
