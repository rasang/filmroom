#!/usr/bin/env python3
"""Generate trusted Android stock metadata from the packaged scientific catalog."""
from pathlib import Path
import hashlib
import json
import re

root = Path(__file__).resolve().parents[1]
assets = root / 'app/src/main/assets/engine-data'
source = assets / 'profile_catalog.json'
android = root / 'app/src/main/java/dev/filmroom'
selected = [row for row in json.loads(source.read_text())['profiles']
            if row['kind'] in ('negative', 'reversal')]
assert len({row['id'] for row in selected}) == len(selected)
assert all(re.fullmatch(r'[a-z][a-z_0-9]*', row['id']) for row in selected)
imported = [row for row in selected if row.get('source') == 'spektralab-2.5']
assert all(type(row['monochrome']) is bool and type(row['motion']) is bool for row in imported)

def replace(target, label, lines):
    path = android / target
    content = path.read_text()
    start, end = f'    // BEGIN GENERATED {label}', f'    // END GENERATED {label}'
    output, count = re.subn(re.escape(start) + '.*?' + re.escape(end),
                            lambda _: '\n'.join([start, *lines, end]), content, flags=re.S)
    assert count == 1, path
    path.write_text(output)

lines = [
    f'    const val catalogSha256="{hashlib.sha256(source.read_bytes()).hexdigest()}"',
    '    val kinds:Map<String,FrameAppearanceContext.FilmKind> = mapOf(',
    *(f'        "{row["id"]}" to FrameAppearanceContext.FilmKind.{row["kind"].upper()},'
      for row in selected),
    '    )',
]
def set_lines(name, ids, private=False):
    ids = list(ids)
    prefix = 'private ' if private else ''
    if not ids:
        return [f'    {prefix}val {name} = emptySet<String>()']
    return [f'    {prefix}val {name} = setOf(', *(f'        "{v}",' for v in ids), '    )']

lines += set_lines('importedFilms', (row['id'] for row in imported))
lines += set_lines('importedMonochromeFilms', (row['id'] for row in imported if row['monochrome']))
lines += set_lines('importedMotionFilms', (row['id'] for row in imported if row['motion']))
replace('border/FrameAppearanceContext.kt', 'CATALOG', lines)

db = json.loads((assets / 'filters/neutral_print_filters.json').read_text())
imported_ids = {row['id'] for row in imported}
replace('model/BwNeutralFilterEntries.kt', 'IMPORTED NEUTRAL PAIRS',
        set_lines('imported', sorted(f'{film}|{paper}|{light}'
                                    for paper, lights in db.items()
                                    for light, films in lights.items()
                                    for film in films if film in imported_ids), private=True))
replace('diagnostics/DiagnosticTypes.kt', 'IMPORTED DIAGNOSTIC IDS',
        [f'    {row["id"].upper()}("{row["id"]}"),' for row in imported])
