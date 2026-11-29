#!/usr/bin/env python3
"""Validate the actual GLES 2 fallback shaders, including reserved identifiers."""
import json
import pathlib
import re
import subprocess
import tempfile
root = pathlib.Path(__file__).resolve().parents[1]
java = (root / "android-tv/app/src/main/java/io/github/switchframetap/tv/LiteRenderer.java").read_text()
with tempfile.TemporaryDirectory() as tmp:
    for name, stage in [("VS", "vert"), ("FS", "frag")]:
        expr = re.search(r'private static final String ' + name + r'\s*=\s*(.*?);\s*\n', java, re.S).group(1)
        source = "".join(json.loads(s) for s in re.findall(r'"(?:\\.|[^"\\])*"', expr))
        path = pathlib.Path(tmp) / ("lite." + stage)
        path.write_text("#version 100\n" + source)
        subprocess.run(["glslangValidator", "-S", stage, str(path)], check=True)
        print("PASS: Lite " + stage)
    subprocess.run(["glslangValidator", "-l", str(pathlib.Path(tmp)/"lite.vert"), str(pathlib.Path(tmp)/"lite.frag")], check=True)
