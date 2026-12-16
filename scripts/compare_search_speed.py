#!/usr/bin/env python3
"""Compare cold search and the first three covers in two CloudStream builds."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
from pathlib import Path
from statistics import median
import subprocess
import tarfile
import tempfile

from check_sites import LIBRARIES, ROOT, RUNTIME, modules, probe
from kotlin_build import compile_cached


def git(*args):
    return subprocess.check_output(['git', '-C', str(ROOT), *args])


def compile_group(tools, cache, label, sources, entry, extra=()):
    digest = hashlib.sha256()
    for path in sorted(sources):
        digest.update(path.name.encode() + b'\0' + hashlib.sha256(path.read_bytes()).digest())
    for path in extra:
        digest.update((path / '.fingerprint').read_bytes())
    for path in [RUNTIME, ROOT / 'common/tools/toolchain.json', ROOT / 'scripts/kotlin_build.py']:
        digest.update(path.read_bytes())
    key = digest.hexdigest()
    destination = cache / label / key
    compile_cached(tools, sorted(sources), destination, key, entry, extra)
    return destination


def build(root, selected, tools, cache):
    providers = {}
    sources = []
    for module in selected:
        folder = root / module['folder'].relative_to(ROOT)
        manifest = folder / 'plugin.json'
        if manifest.is_file():
            config = json.loads(manifest.read_text())
            if config['id'] == module['id']:
                providers[module['id']] = config
                sources.extend((folder / 'src/main/kotlin').rglob('*.kt'))
    core = compile_group(tools, cache, 'common', list((root / 'common/kotlin').rglob('*.kt')),
                         'com/cloudextensions/russian/ReliableProvider.class')
    if not providers:
        return core, [], providers
    entry = next(iter(providers.values()))['entryClass'].replace('.', '/') + '.class'
    classes = compile_group(tools, cache, 'providers', sources, entry, [core])
    return core, [classes], providers


def revision_build(revision, selected, tools, cache):
    with tempfile.TemporaryDirectory(prefix='search-speed-') as directory:
        root = Path(directory)
        archive = root / 'baseline.tar'
        folders = [str(m['folder'].relative_to(ROOT)) for m in selected]
        # Archive only folders present in the baseline.
        paths = git('ls-tree', '-d', '-r', '--name-only', revision, '--', *folders).decode().splitlines()
        existing = [folder for folder in folders if folder in paths]
        archive.write_bytes(git('archive', revision, '--', 'common/kotlin', *existing))
        with tarfile.open(archive) as bundle:
            bundle.extractall(root, filter='data')
        return build(root, selected, tools, cache)


def observation(result):
    search = result['checks'].get('search', {})
    return {
        'status': search.get('status', result['checks'].get('registration', {}).get('status', result['status'])),
        'ms': search.get('ms'),
        'cards': search.get('count', 0),
        'covers': sum(s['checks'].get('listing_cover', {}).get('status') == 'ok'
                      for s in result['samples']),
    }


def run_pair(module, before, after, libraries, harness, query, runs):
    def measure(build_result):
        core, classes, providers = build_result
        provider = providers.get(module['id'])
        if provider is None:
            return {'status': 'missing_provider', 'ms': None, 'cards': 0, 'covers': 0}
        return observation(probe(provider, [harness, core, *libraries, *classes[:-1]],
                                 classes[-1], 1, query, speed=True))

    pairs = []
    for index in range(runs):
        if index % 2:
            second, first = measure(after), measure(before)
        else:
            first, second = measure(before), measure(after)
        pairs.append({'before': first, 'after': second})
    return module['id'], pairs


def print_result(name, pairs):
    successful = [p for p in pairs if p['before']['status'] == p['after']['status'] == 'ok']
    if not successful:
        print(f'{name:22} no comparable searches · ' +
              ', '.join(f"{p['before']['status']}/{p['after']['status']}" for p in pairs), flush=True)
        return
    before, after = (median(p[k]['ms'] for p in successful) for k in ('before', 'after'))
    ratios = [p['after']['ms'] / max(1, p['before']['ms']) for p in successful]
    lower_coverage = sum(any(p['after'][k] < p['before'][k] for k in ('cards', 'covers'))
                         for p in successful)
    verdict = 'mixed'
    if len(successful) < 3 or len(successful) != len(pairs):
        verdict = 'insufficient'
    elif max(ratios) <= .95 and not lower_coverage:
        verdict = 'faster'
    elif min(ratios) >= 1.05:
        verdict = 'slower'
    coverage = []
    for metric in ('cards', 'covers'):
        old, new = (median(p[k][metric] for p in successful) for k in ('before', 'after'))
        coverage.append(f'{metric} {old:g} → {new:g}')
    print(f'{name:22} {before:7.0f} → {after:7.0f} ms · {len(successful)}/{len(pairs)} pairs'
          f' · {", ".join(coverage)} · {lower_coverage} coverage drops · {verdict}', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', default='HEAD^', help='Baseline Git revision')
    parser.add_argument('--provider', action='append', help='Provider ID. Defaults to all Russian plugins.')
    parser.add_argument('--query', default='русская')
    parser.add_argument('--runs', type=int, default=1, help='Use 3 or more for a repeatability check')
    parser.add_argument('--workers', type=int, default=4)
    parser.add_argument('--tools', type=Path, default=ROOT / '.tools')
    parser.add_argument('--cache', type=Path, default=ROOT / '.release/search-speed-cache')
    parser.add_argument('--output', type=Path, default=ROOT / '.release/search-speed.json')
    for label in ('before', 'after'):
        parser.add_argument(f'--{label}-classes', type=Path, nargs='+', metavar='DIR',
                            help='Reuse precompiled shared core and provider class directories in that order')
    args = parser.parse_args()
    if min(args.runs, args.workers) < 1:
        parser.error('--runs and --workers must be positive')
    selected = [m for m in modules() if m['id'] in args.provider] if args.provider else [
        m for m in modules() if m['language'] == 'ru']
    if not selected or (args.provider and set(args.provider) != {m['id'] for m in selected}):
        parser.error('Unknown provider ID')
    tools, cache = args.tools.resolve(), args.cache.resolve()
    libraries = [tools / item['file'] for item in json.loads(RUNTIME.read_text())]
    libraries += [tools / filename for filename in LIBRARIES]
    if any(not path.is_file() for path in libraries):
        parser.error('Fetch both Kotlin toolchain manifests before benchmarking')
    baseline = git('rev-parse', '--verify', args.base + '^{commit}').decode().strip()
    providers = {m['id']: m for m in selected}
    def prepared(paths):
        if len(paths) < 2 or any(not p.is_dir() for p in paths):
            parser.error('Provide a compiled core directory and at least one provider directory')
        return paths[0], paths[1:], providers

    before = prepared(args.before_classes) if args.before_classes else revision_build(baseline, selected, tools, cache)
    after = prepared(args.after_classes) if args.after_classes else build(ROOT, selected, tools, cache)
    probes = ROOT / 'common/probes'
    probe_sources = [probes / 'android/content/Context.kt',
                     probes / 'com/cloudextensions/probes/SiteHealthProbe.kt']
    harness = compile_group(tools, cache, 'probe', probe_sources,
                            'com/cloudextensions/probes/SiteHealthProbeKt.class', [after[0]])
    results = {}
    with ThreadPoolExecutor(args.workers) as pool:
        pending = [pool.submit(run_pair, m, before, after, libraries, harness, args.query, args.runs)
                   for m in selected]
        for future in as_completed(pending):
            name, pairs = future.result()
            results[name] = pairs
            print_result(name, pairs)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({'baseline': baseline, 'query': args.query,
                                       'runs': args.runs, 'providers': results}, ensure_ascii=False, indent=2) + '\n')


if __name__ == '__main__':
    main()
