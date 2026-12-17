#!/usr/bin/env python3
"""Векторные ресурсы Android из Material Symbols (Apache 2.0, google/material-design-icons).

Скрипт скачивает SVG начертания Outlined 24 px и пишет их в
app/src/main/res/drawable/ms_ИМЯ.xml.

    tools/material-symbols.py map history settings ...
"""
import re
import sys
import urllib.request
from pathlib import Path

URL = "https://raw.githubusercontent.com/google/material-design-icons/master/symbols/web/{0}/materialsymbolsoutlined/{0}_24px.svg"
OUT = Path(__file__).resolve().parent.parent / "app/src/main/res/drawable"

# У Material Symbols область рисования 0 -960 960 960: координаты y отрицательные,
# поэтому группа сдвигается на 960 вниз.
TEMPLATE = """<?xml version="1.0" encoding="utf-8"?>
<!-- Material Symbols Outlined "{name}", Apache License 2.0, google/material-design-icons. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="960"
    android:viewportHeight="960">
    <group android:translateY="960">
{paths}
    </group>
</vector>
"""


def convert(name: str) -> str:
    with urllib.request.urlopen(URL.format(name), timeout=20) as r:
        svg = r.read().decode()
    if 'viewBox="0 -960 960 960"' not in svg:
        raise ValueError(f"{name}: неожиданная область рисования")
    paths = re.findall(r'<path d="([^"]+)"', svg)
    if not paths:
        raise ValueError(f"{name}: нет path")
    body = "\n".join(
        f'        <path\n            android:fillColor="@android:color/white"\n            android:pathData="{d}" />'
        for d in paths
    )
    return TEMPLATE.format(name=name, paths=body)


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    OUT.mkdir(parents=True, exist_ok=True)
    for name in sys.argv[1:]:
        if not re.fullmatch(r"[a-z0-9_]+", name):
            print(f"{name}: недопустимое имя", file=sys.stderr)
            return 2
        (OUT / f"ms_{name}.xml").write_text(convert(name), encoding="utf-8")
        print(f"ms_{name}.xml")
    return 0


if __name__ == "__main__":
    sys.exit(main())
