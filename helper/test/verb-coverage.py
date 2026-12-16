#!/usr/bin/env python3
"""Generate a per-verb coverage table from commands.def and fail on any uncovered verb."""
import argparse
import ast
from pathlib import Path
import re
import sys

C_TOKEN = re.compile(r'//[^\n]*|/\*.*?\*/|"((?:[^"\\]|\\.)*)"', re.S)
PY_TOKEN = re.compile(
    r'#[^\n]*|"""(.*?)"""|\'\'\'(.*?)\'\'\'|"((?:[^"\\]|\\.)*)"|\'((?:[^\'\\]|\\.)*)\'',
    re.S,
)
SH_TOKEN = re.compile(r'#[^\n]*|"((?:[^"\\]|\\.)*)"|\'([^\']*)\'', re.S)

# Verbs also driven by a dedicated fuzz target beyond the main parser target.
DEDICATED_TARGETS = {
    'ARM': ['recovery'],
    'BEAT': ['recovery'],
    'RECOVER': ['recovery'],
    'STATUS': ['recovery'],
    'SHELL': ['recovery'],
    'RENEW': ['recovery'],
    'EZSPPROBE': ['ezsp'],
    'EZSPSTART': ['ezsp'],
    'EZSPJOIN': ['ezsp'],
    'EZSPSTOP': ['ezsp'],
    'EZSPSTATUS': ['ezsp'],
    'STKI2C': ['sensors'],
    'VI530X': ['sensors'],
    'CHT8305': ['sensors'],
    'GPIOWATCH': ['sensors'],
    'GPIOREAD': ['sensors'],
    'RELAYREAD': ['sensors'],
    'GPIOV1': ['sensors'],
    'GPIORESET': ['sensors'],
    'GPIOSUBSCRIBE': ['sensors'],
}


def load_manifest(helper_dir: Path) -> list[tuple[str, str]]:
    commands_def = helper_dir / 'src/commands.def'
    entries = re.findall(r'^COMMAND\(\s*([A-Z][A-Z0-9_]*)\s*,\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*\)',
                         commands_def.read_text(), re.M)
    if not entries:
        raise RuntimeError(f'No COMMAND(...) entries found in {commands_def}')
    return entries


def load_declared_handlers(helper_dir: Path) -> set[str]:
    declared = set()
    sources = list(sorted((helper_dir / 'src').glob('*.h')))
    dispatch_c = helper_dir / 'src/dispatch.c'
    if dispatch_c.exists():
        sources.append(dispatch_c)
    for path in sources:
        text = re.sub(r'//[^\n]*|/\*.*?\*/', '', path.read_text(errors='ignore'), flags=re.S)
        declared.update(re.findall(r'\bvoid\s+(cmd_[a-zA-Z0-9_]+)\s*\(', text))
    return declared


def load_fuzz_seeds(helper_dir: Path) -> tuple[set[str], dict[str, list[str]]]:
    seeds_path = helper_dir / 'fuzz/seeds.py'
    tree = ast.parse(seeds_path.read_text(), filename=str(seeds_path))
    seeded: set[str] = set()
    for node in tree.body:
        if not isinstance(node, ast.Assign) or len(node.targets) != 1 or not isinstance(node.targets[0], ast.Name):
            continue
        name = node.targets[0].id
        if name == 'args' and isinstance(node.value, ast.Dict):
            for key in node.value.keys:
                if isinstance(key, ast.Constant) and isinstance(key.value, str):
                    seeded.add(key.value)
        elif name == 'noargs' and isinstance(node.value, ast.Call):
            if (node.value.args and isinstance(node.value.args[0], ast.Call)
                    and isinstance(node.value.args[0].func, ast.Attribute)
                    and node.value.args[0].func.attr == 'split'
                    and isinstance(node.value.args[0].func.value, ast.Constant)
                    and isinstance(node.value.args[0].func.value.value, str)):
                seeded.update(node.value.args[0].func.value.value.split())
    targets: dict[str, list[str]] = {}
    for verb in seeded:
        targets[verb] = ['parser'] + list(DEDICATED_TARGETS.get(verb, []))
    return seeded, targets


def extract_literals(path: Path) -> list[str]:
    text = path.read_text(errors='ignore')
    if path.suffix in ('.c', '.h'):
        return [m.group(1) for m in C_TOKEN.finditer(text) if m.group(1) is not None]
    if path.suffix == '.py':
        return [
            next(g for g in m.groups() if g is not None)
            for m in PY_TOKEN.finditer(text)
            if any(g is not None for g in m.groups())
        ]
    return [
        next(g for g in m.groups() if g is not None)
        for m in SH_TOKEN.finditer(text)
        if any(g is not None for g in m.groups())
    ]


def load_unit_coverage(helper_dir: Path, verbs: list[str]) -> dict[str, list[str]]:
    excluded = {'sysexec_stub.c', 'contract-check.sh', 'verb-coverage.py', 'verb_coverage_test.py'}
    hits: dict[str, list[str]] = {v: [] for v in verbs}
    patterns = {v: re.compile(r'(?:^|\\n|\n|\s)' + re.escape(v) + r'(?:$|\\n|\\r|\n|\r|\s)') for v in verbs}
    test_dir = helper_dir / 'test'
    for path in sorted(test_dir.rglob('*')):
        if not path.is_file() or path.suffix not in ('.c', '.h', '.py', '.sh') or path.name in excluded:
            continue
        literals = extract_literals(path)
        for verb, pattern in patterns.items():
            if any(pattern.search(lit) for lit in literals):
                hits[verb].append(str(path.relative_to(test_dir)))
    return hits


def load_readme_verbs(helper_dir: Path) -> set[str]:
    text = (helper_dir / 'README.md').read_text()
    proto = text.split('## Protocol', 1)[1].split('\n## ', 1)[0]
    found: set[str] = set()
    for line in proto.splitlines():
        if line.startswith('|'):
            cells = line.split('|')
            if len(cells) >= 2:
                found.update(re.findall(r'`([A-Z][A-Z0-9_]*)', cells[1]))
    return found


def render_table(entries, declared, fuzz_targets, unit_hits, readme_verbs) -> str:
    lines = [
        '| Verb | Handler | Fuzz targets | Unit tests | README |',
        '| --- | --- | --- | --- | --- |',
    ]
    for verb, handler in entries:
        h = handler if handler in declared else f'{handler} (UNDECLARED)'
        ft = ', '.join(fuzz_targets.get(verb, [])) or 'MISSING'
        ut = ', '.join(unit_hits.get(verb, [])) or 'MISSING'
        rm = 'yes' if verb in readme_verbs else 'MISSING'
        lines.append(f'| `{verb}` | `{h}` | {ft} | {ut} | {rm} |')
    return '\n'.join(lines) + '\n'


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--helper', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--table', action='store_true', help='print the generated Markdown coverage table')
    parser.add_argument('--output', type=Path, help='write the generated Markdown coverage table to PATH')
    args = parser.parse_args()

    helper_dir = args.helper.resolve()
    entries = load_manifest(helper_dir)
    verbs = [v for v, _ in entries]
    declared = load_declared_handlers(helper_dir)
    seeded, fuzz_targets = load_fuzz_seeds(helper_dir)
    unit_hits = load_unit_coverage(helper_dir, verbs)
    readme_verbs = load_readme_verbs(helper_dir)

    table = render_table(entries, declared, fuzz_targets, unit_hits, readme_verbs)
    if args.output:
        args.output.write_text(table)
    if args.table:
        sys.stdout.write(table)

    missing_decl = [f'{v} ({h})' for v, h in entries if h not in declared]
    missing_fuzz = [v for v in verbs if v not in seeded]
    missing_unit = [v for v in verbs if not unit_hits[v]]
    missing_readme = [v for v in verbs if v not in readme_verbs]

    failed = False
    if missing_decl:
        print('FAIL: verb handler missing header declaration:', ', '.join(missing_decl), file=sys.stderr)
        failed = True
    if missing_fuzz:
        print('FAIL: verb(s) without fuzz seed coverage:', ', '.join(missing_fuzz), file=sys.stderr)
        failed = True
    if missing_unit:
        print('FAIL: verb(s) without wire-level unit test coverage:', ', '.join(missing_unit), file=sys.stderr)
        failed = True
    if missing_readme:
        print('FAIL: verb(s) missing from helper/README.md Protocol table:', ', '.join(missing_readme), file=sys.stderr)
        failed = True

    if failed:
        return 1
    print(f'verb coverage OK — {len(verbs)} verbs: 100% declared, 100% fuzz-seeded, 100% unit-tested, 100% documented')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
