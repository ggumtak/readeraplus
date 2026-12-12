"""Verify two full APKs and build a local, unpublished feed from their actual bytes."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

tools, old, new, output = map(Path, sys.argv[1:])
cert = 'ea9aed1a60878b4ed5635c873d94268540106d332eb4cd814f5d127c06ab9e1c'
package = 'com.ggumtak.readeraplus'


def inspect(path):
    def run(tool, *args):
        return subprocess.check_output([tools / tool, *args, path], text=True)

    signers = re.findall(r'^Signer #\d+ certificate SHA-256 digest: (\w+)$',
                         run('apksigner', 'verify', '--print-certs'), re.M)
    info = re.search(r"^package: name='([^']+)' versionCode='(\d+)'", run('aapt', 'dump', 'badging'))
    if signers != [cert] or not info or info[1] != package:
        raise SystemExit('Unexpected APK signer or package')
    build = int(info[2])
    name = f'ReaderaPlus-{build}.apk'
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    print(package, build, signers[0], digest, path.stat().st_size)
    return build, dict(name=name, size=path.stat().st_size, state='uploaded', digest='sha256:' + digest,
                       browser_download_url='https://github.com/ggumtak/readeraplus/releases/download/latest/' + name)


base, previous = inspect(old)
version, candidate = inspect(new)
if base != 221 or version <= base or previous['digest'] != 'sha256:3ce94d9208d174e1768b81f4140d7786726cf573dd8d7cf7817cc9b8004a5589':
    raise SystemExit('Expected full published 221 and a strictly newer candidate')
output.write_text(json.dumps(dict(tag_name='latest', draft=False, prerelease=True, assets=[candidate, previous])))
