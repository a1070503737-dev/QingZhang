#!/usr/bin/env python3
"""Verify release APK ABI filtering, uncompressed native libs, OCR slimming, and optional 16 KB alignment."""

import argparse
from pathlib import Path
import subprocess
import sys
import zipfile

from verify_update import tool


def verify_packaging(apk: Path, check_alignment: bool = False) -> None:
    if not apk.is_file():
        raise ValueError(f'找不到 APK 文件：{apk}')

    with zipfile.ZipFile(apk) as zf:
        names = zf.namelist()
        so_files = [n for n in names if n.startswith('lib/') and n.endswith('.so')]
        if not so_files:
            raise ValueError('发布 APK 缺少原生库 (.so)')

        abis = {n.split('/', 2)[1] for n in so_files if len(n.split('/')) >= 3}
        if abis != {'arm64-v8a'}:
            raise ValueError(f'期望仅包含 arm64-v8a 原生库，实际发现：{sorted(abis)}')

        for name in so_files:
            info = zf.getinfo(name)
            if info.compress_type != zipfile.ZIP_STORED:
                raise ValueError(f'16 KB 页对齐要求原生库保持未压缩 (STORED)：{name}')

        forbidden = [
            n for n in names
            if n.startswith('assets/ocr/') or 'tesseract' in n.lower() or 'lept' in n.lower()
        ]
        if forbidden:
            raise ValueError(f'检测到不应存在的 Tesseract/Leptonica 残留：{forbidden[:10]}')

    if check_alignment:
        resolved = str(apk.resolve())
        subprocess.run([tool('zipalign'), '-c', '-P', '16', '4', resolved], check=True)

    print(f'校验通过：{apk.name} 仅含 arm64-v8a（{len(so_files)} 个未压缩 .so），无 Tesseract 残留。')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--check-alignment', action='store_true', help='run zipalign -c -P 16 4 check')
    args = parser.parse_args()
    try:
        verify_packaging(args.apk, check_alignment=args.check_alignment)
    except (ValueError, OSError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(f'打包校验失败：{error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
