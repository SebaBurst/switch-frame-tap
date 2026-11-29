#!/usr/bin/env python3
"""Extract the actual Android FSR shader strings and validate GLSL ES offline."""
import pathlib
import re
import json
import subprocess
import tempfile

root = pathlib.Path(__file__).resolve().parents[1]
java = (root / "android-tv/app/src/main/java/io/github/switchframetap/tv/FsrPass.java").read_text()
amd = root / "third_party/fsr1"

def strings(expr):
    return "".join(json.loads(s) for s in re.findall(r'"(?:\\.|[^"\\])*"', expr))

def expr(name):
    return re.search(r'String ' + name + r'\s*=\s*(.*?);\s*\n', java, re.S).group(1)

header = strings(expr("HEADER"))
common = (amd / "ffx_a.h").read_text()
fsr = (amd / "ffx_fsr1.h").read_text()
# Mirror the exact runtime GLSL ES compatibility substitutions.
for old, new in re.findall(r'\.replace\("([^"]+)", "([^"]+)"\)', java):
    assert old in fsr, old
    fsr = fsr.replace(old, new)
with tempfile.TemporaryDirectory() as tmp:
    for name, stage, source in [
        ("vertex", "vert", strings(expr("VS"))),
        ("easu", "frag", header + common + "\n" + strings(expr("e")) + fsr + strings(re.search(r'easu=link\(.*?\+fsr\+(.*?)\);', java, re.S).group(1))),
        ("rcas", "frag", header + common + "\n" + strings(expr("r")) + fsr + strings(re.search(r'rcas=link\(.*?\+fsr\+(.*?)\);', java, re.S).group(1))),
    ]:
        path = pathlib.Path(tmp) / (name + "." + stage)
        path.write_text(source)
        subprocess.run(["glslangValidator", "-S", stage, str(path)], check=True)
        print("PASS:", name)
