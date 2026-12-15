"""One-shot SSH receiver. Only complete, checksum-verified APKs may enter the manifest."""

import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile


def publish(directory, stream):
    release = json.loads(stream.readline())
    name = release['versionName']
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', name) or release['size'] <= 0:
        raise ValueError('Invalid APK metadata')
    latest = directory / 'latest.json'
    apk = directory / f'evcam-{name}.apk'
    with (directory / '.publish.lock').open('a') as lock, tempfile.TemporaryDirectory(dir=directory) as temp:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if latest.exists() and json.loads(latest.read_bytes())['versionCode'] >= release['versionCode']:
            raise ValueError('versionCode must increase')
        pending = Path(temp) / apk.name
        digest = hashlib.sha256()
        with pending.open('wb') as output:
            while chunk := stream.read(256 * 1024):
                if output.tell() + len(chunk) > release['size']:
                    raise ValueError('Excess APK data')
                digest.update(chunk)
                output.write(chunk)
            if output.tell() != release['size'] or digest.hexdigest() != release['sha256']:
                raise ValueError('Incomplete or invalid APK upload')
            output.flush()
            os.fsync(output.fileno())
        pending.chmod(0o644)
        try:
            os.link(pending, apk)
        except FileExistsError:
            # A previous upload can have succeeded just before the manifest switch failed.
            existing = hashlib.sha256()
            with apk.open('rb') as saved:
                while chunk := saved.read(256 * 1024):
                    existing.update(chunk)
            if existing.digest() != digest.digest():
                raise ValueError('Refusing to replace an existing APK')
        manifest = Path(temp) / 'latest.json'
        with manifest.open('w', encoding='utf-8') as output:
            json.dump(release, output, ensure_ascii=False, indent=2)
            output.write('\n')
            output.flush()
            os.fsync(output.fileno())
        manifest.chmod(0o644)
        os.replace(manifest, latest)


if __name__ == '__main__':
    directory = Path('/var/www/evcam.a-z.xin/update')
    if sys.argv[1:] == ['latest']:
        latest = directory / 'latest.json'
        sys.stdout.buffer.write(latest.read_bytes() if latest.exists() else b'null')
    elif sys.argv[1:] == ['publish']:
        publish(directory, sys.stdin.buffer)
    else:
        raise SystemExit('Expected latest or publish.')
