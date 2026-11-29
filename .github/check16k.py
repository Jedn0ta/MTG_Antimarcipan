#!/usr/bin/env python3
"""Zkontroluje zarovnání LOAD segmentů všech .so v APK/AAB na 16 KB."""
import sys, zipfile, struct
bad = 0
for path in sys.argv[1:]:
    z = zipfile.ZipFile(path)
    for n in z.namelist():
        if not n.endswith('.so'): continue
        d = z.read(n)
        if d[:4] != b'\x7fELF': continue
        is64 = d[4] == 2
        if is64:
            phoff, = struct.unpack_from('<Q', d, 0x20); phentsize, phnum = struct.unpack_from('<HH', d, 0x36)
        else:
            phoff, = struct.unpack_from('<I', d, 0x1C); phentsize, phnum = struct.unpack_from('<HH', d, 0x2A)
        aligns = []
        for i in range(phnum):
            off = phoff + i * phentsize
            ptype, = struct.unpack_from('<I', d, off)
            if ptype != 1: continue
            align = struct.unpack_from('<Q', d, off + 48)[0] if is64 else struct.unpack_from('<I', d, off + 28)[0]
            aligns.append(align)
        ok = all(a >= 16384 for a in aligns)
        if not ok and ('arm64' in n or 'x86_64' in n): bad += 1
        print(('OK   ' if ok else 'BAD  ') + n + ' ' + str(min(aligns) if aligns else '-'))
print('16KB: ' + ('vse v poradku' if bad == 0 else f'{bad} knihoven (64bit) neni zarovnano'))
