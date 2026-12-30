"""Is an APK made from this code? Compares every file of two APKs, all but the signature.

    python movixio/compare.py Movixio-Player-1.0.7.apk app/build/outputs/apk/player/release/app-player-release-unsigned.apk
"""
import re
import sys
import zipfile


def files(path):
    with zipfile.ZipFile(path) as z:
        return {i.filename: i.CRC for i in z.infolist() if not re.match(r'META-INF/[^/]+\.(SF|RSA|DSA|EC|MF)$', i.filename)}


a, b = (files(p) for p in sys.argv[1:3])
diff = sorted(n for n in a.keys() | b.keys() if a.get(n) != b.get(n))
for n in diff:
    print('different' if n in a and n in b else 'only in the first' if n in a else 'only in the second', n)
print(f'{len(a)} files, {len(diff)} different')
sys.exit(bool(diff))
