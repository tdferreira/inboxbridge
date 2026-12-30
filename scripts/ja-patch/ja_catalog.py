#!/usr/bin/env python3
"""Maintain fork translations without executing JavaScript or writing partial merges."""
import argparse
import json
from pathlib import Path
import re
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
CATALOGS = ROOT / 'admin-ui/src/lib/i18n/locales'
LOCALES = 'ja zh pl uk fi sv it el nl bg hr cs da et hu ga lv lt mt ro sk sl'.split()
CATALOG_LOCALES = ['de', 'es', 'fr', 'pt-PT', 'pt-BR', *LOCALES]
TOKEN = re.compile(r'\{\w+\}', re.ASCII)
MODULE = re.compile(r'\s*const dictionary = (\{.*\})\s*export default dictionary\s*', re.DOTALL)


def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f'Duplicate key: {key}')
        result[key] = value
    return result


def parse_json(text):
    values = json.loads(text, object_pairs_hook=unique_pairs)
    if not isinstance(values, dict) or not all(isinstance(v, str) for v in values.values()):
        raise ValueError('Expected a JSON object with string translations')
    return values


def read_catalog(path):
    match = MODULE.fullmatch(path.read_text(encoding='utf-8'))
    if not match:
        raise ValueError(f'Unexpected module format in {path.name}')
    return parse_json(match[1])


def render(values):
    return 'const dictionary = ' + json.dumps(values, ensure_ascii=False, indent=2) + '\n\nexport default dictionary\n'


def invalid_entries(english, catalog):
    invalid = []
    for key, text in catalog.items():
        if key not in english:
            continue
        # Order varies between languages, but repeated tokens must be preserved.
        if (not text.strip() or sorted(TOKEN.findall(text)) != sorted(TOKEN.findall(english[key]))
                or re.search(r'[{}]', TOKEN.sub('', text))):
            invalid.append(key)
    return invalid


def update(path, english, catalog, patch=None):
    if patch is None:  # Only an explicit prune may drop obsolete translations.
        candidate = {k: v for k, v in catalog.items() if k in english}
    else:
        candidate = {**catalog, **patch}
        unknown = candidate.keys() - english.keys()
        if unknown:
            raise ValueError('Unknown keys: ' + ', '.join(sorted(unknown)))
        # A rebase can remove keys and change tokens at once. Allow prune
        # first, then require merge to resolve every outstanding mismatch.
        invalid = invalid_entries(english, candidate)
        if invalid:
            raise ValueError('Empty translations or placeholder mismatch: ' + ', '.join(invalid))
    ordered = {k: candidate[k] for k in english if k in candidate}
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        output = Path(tmp) / path.name
        output.write_text(render(ordered), encoding='utf-8')
        output.replace(path)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--locale', choices=CATALOG_LOCALES, default='ja')
    parser.add_argument('action', choices=['status', 'missing', 'merge', 'prune', 'check'])
    parser.add_argument('patch', nargs='?', help='JSON file for merge, or - for stdin')
    args = parser.parse_args(argv)
    if (args.action == 'merge') != (args.patch is not None):
        parser.error('Only merge takes a required JSON file or -')
    path = CATALOGS / f'{args.locale}.js'
    english = read_catalog(CATALOGS / 'en.js')
    catalog = read_catalog(path) if path.exists() else {}
    if args.action == 'merge':
        text = sys.stdin.read() if args.patch == '-' else Path(args.patch).read_text(encoding='utf-8')
        # Accept the original fork's comma-terminated JSON entry fragments too.
        if text.lstrip().startswith('"'):
            text = '{' + text.rstrip().removesuffix(',') + '}'
        update(path, english, catalog, parse_json(text))
    elif args.action == 'prune':
        update(path, english, catalog)
    else:
        missing = {k: v for k, v in english.items() if not catalog.get(k, '').strip()}
        if args.action == 'missing':
            print(json.dumps(missing, ensure_ascii=False, indent=2))
            return 0
        obsolete = sorted(catalog.keys() - english.keys())
        invalid = invalid_entries(english, catalog)
        ordered = list(catalog) == [k for k in english if k in catalog]
        print(f'{args.locale}: {len(catalog)}/{len(english)} entries, {len(missing)} missing, '
              f'{len(obsolete)} obsolete, {len(invalid)} invalid, ordered={ordered}')
        for label, keys in [('missing', missing), ('obsolete', obsolete), ('invalid', invalid)]:
            if keys:
                print(f'{label}: ' + ', '.join(keys))
        if args.action == 'check' and (missing or obsolete or invalid or not ordered):
            return 1
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError) as error:
        sys.exit(str(error))
