#!/usr/bin/env python3
"""Baut app/src/main/assets/index.html aus web/index.template.html (Schriften als Base64 eingebettet).
Aufruf: python3 web/build.py   (danach index.html mit committen)"""
import base64, pathlib
root = pathlib.Path(__file__).resolve().parent
b64 = lambda n: base64.b64encode((root / 'fonts' / n).read_bytes()).decode()
t = (root / 'index.template.html').read_text(encoding='utf-8')
t = t.replace('@@C059_ROMAN@@', b64('c059-Roman.woff2')).replace('@@C059_BOLD@@', b64('c059-Bold.woff2'))
out = root.parent / 'app/src/main/assets/index.html'
out.write_text(t, encoding='utf-8')
print('geschrieben:', out, len(t), 'Bytes')
