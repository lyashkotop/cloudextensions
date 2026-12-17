#!/usr/bin/env python3
"""Exercise registered CloudStream providers with the JVM SDK and report counts and statuses."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
from urllib.parse import urlsplit

from build_repository import ROOT, modules
from kotlin_build import LIBRARIES, compile_cached, compile_sources

RUNTIME = ROOT / 'common/tools/probe-toolchain.json'
FOCUSED = {
    'DarknessPorn', 'Ebalka', 'EPorner', 'HurtSex', 'NoodleMagazine', 'PornoRussia', 'Strip2',
    'ThisVid', 'TubeBDSM', 'TubeSafari',
}
QUERIES = {'en': 'woman', 'ru': 'женщина', 'ja': 'カップル'}
STAGES = {
    'home': 'Home', 'search': 'Search', 'next_page': 'Page 2', 'listing_cover': 'Listing image',
    'detail': 'Details', 'tags': 'Tags', 'recommendations': 'Related', 'detail_cover': 'Detail image', 'video': 'Stream',
}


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


def build_cached_sources(root, selected, tools, cache):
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


def proxy_options():
    options = []
    for scheme in ('http', 'https'):
        proxy = urlsplit(os.environ.get(f'{scheme.upper()}_PROXY', os.environ.get(f'{scheme}_proxy', '')))
        if proxy.hostname:
            options += [f'-D{scheme}.proxyHost={proxy.hostname}', f'-D{scheme}.proxyPort={proxy.port or 80}']
    return options


def probe(module, libraries, classes, sample_count, query=None, search_only=False, *, speed=False, home_only=False):
    mode = 'home-only' if home_only else 'search-speed' if speed else 'search-only' if search_only else None
    java_options = ['-Xmx320m', '-XX:ActiveProcessorCount=2', '-XX:TieredStopAtLevel=1'] if home_only else []
    command = [
        'java', *java_options, *proxy_options(), '-cp', os.pathsep.join(map(str, [*libraries, classes])),
        'com.cloudextensions.probes.SiteHealthProbeKt', module['entryClass'], query or QUERIES[module['language']], str(sample_count),
        *([mode] if mode else []),
    ]
    status = 'probe_error'
    try:
        process = subprocess.run(command, capture_output=True, timeout=45 if home_only else 40 if speed else 155 + 85 * ((sample_count - 1) // 2))
        log = process.stdout
        if process.returncode == 0:
            status = 'complete'
    except subprocess.TimeoutExpired as error:
        log = error.stdout or b''
        status = 'timeout'
    prefix = 'SITE_HEALTH '
    rows = [json.loads(line.removeprefix(prefix)) for line in log.decode(errors='replace').splitlines() if line.startswith(prefix)]
    checks = {row['stage']: row for row in rows if 'sample' not in row}
    samples = {}
    for row in rows:
        if 'sample' in row:
            samples.setdefault(row['sample'], {})[row['stage']] = row
    report = {'provider': module['id'], 'status': status, 'checks': checks,
              'samples': [{'number': number, 'checks': samples[number]} for number in sorted(samples)]}
    completed = [sample['video']['status'] for sample in samples.values() if 'video' in sample]
    if home_only:
        print(module['id'], format_status(checks.get('home')) if 'home' in checks else status, flush=True)
        return report
    if speed:
        return report
    if search_only:
        search = checks.get('search', {})
        repeat = checks.get('repeat_search', {})
        covers = sum(sample['checks'].get('listing_cover', {}).get('status') == 'ok' for sample in report['samples'])
        print(module['id'], search.get('status', status), f"cards={search.get('count', 0)}",
              f"photos={covers}", f"first_ms={search.get('ms', '-')}", f"repeat_ms={repeat.get('ms', '-')}",
              f"next={checks.get('next_page', {}).get('status', '-')}",
              f"empty={checks.get('empty_search', {}).get('status', '-')}", flush=True)
        return report
    print(module['id'], ' '.join(f'{name}={row["status"]}' for name, row in checks.items()) or status,
          'video samples:', ','.join(completed) or 'none', flush=True)
    return report


def format_status(check):
    if not check:
        return '—'
    status = check['status'].replace('_', ' ')
    if check.get('http') is not None:
        status += f" ({check['http']})"
    if 'count' in check:
        status += f" ×{check['count']}"
    if 'populated' in check:
        status += f" · {check['populated']}/{len(check['sections'])} rows"
    if check.get('local'):
        status += ' (local)'
    timed = check['stage'] not in ('tags', 'recommendations')
    if timed and 'ms' in check and check['status'] not in ('not_applicable', 'no_sample'):
        status += f" · {check['ms']} ms"
    return status


def summary(report):
    search_only = report.get('searchOnly')
    stages = {
        'search': 'Search', 'repeat_search': 'Repeat', 'listing_cover': 'Listing image',
        'next_page': 'Page 2', 'empty_search': 'No-match test',
    } if search_only else STAGES
    home_only = report.get('homeOnly')
    if home_only:
        stages = {'home': 'Home'}
    report_type = 'homepage' if home_only else 'search' if search_only else 'source'
    lines = [
        f'## CloudStream {report_type} check', '',
        f"Checked at {report['checkedAt']} · {len(report['providers'])} sources",
        'JVM checks only. × shows counts. Samples are separated by / and — means no measurement.', '',
    ]
    issues = []
    table = [
        '| Source | ' + ' | '.join(stages.values()) + ' |',
        '| ' + ' | '.join(['---'] * (len(stages) + 1)) + ' |',
    ]
    for site in report['providers']:
        cells = [site['provider']]
        failures = []
        if site['status'] != 'complete':
            failures.append('Probe ' + site['status'].replace('_', ' '))
        for stage, label in {'registration': 'Registration', **stages}.items():
            rows = [site['checks'][stage]] if stage in site['checks'] else [
                sample['checks'].get(stage) for sample in site['samples']
            ]
            if stage != 'registration':
                cells.append(' / '.join(format_status(row) for row in rows) or '—')
            for row in rows:
                if row and row['status'] not in ('ok', 'not_applicable'):
                    sample = f" #{row['sample']}" if 'sample' in row else ''
                    failures.append(f'{label}{sample} {format_status(row)}')
        if home_only:
            sections = site['checks'].get('home', {}).get('sections', [])
            for sample in site['samples']:
                row = sample['checks'].get('home_row')
                if row and row['status'] != 'ok':
                    index = sample['number'] - 1
                    name = sections[index] if index < len(sections) else f'#{index + 1}'
                    failures.append(f'{name} {format_status(row)}')
        if failures:
            issues.append(f"- **{site['provider']}** " + ', '.join(failures))
        table.append('| ' + ' | '.join(cells) + ' |')
    if issues:
        lines.extend([f'### Sources with warnings or failures ({len(issues)})', '', *issues, ''])
    return '\n'.join(lines + table) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tools', type=Path, default=ROOT / '.tools')
    parser.add_argument('--output', type=Path, default=ROOT / '.release/site-health.json')
    parser.add_argument('--selection', choices=('focused', 'all'), default=None)
    parser.add_argument('--provider', action='append', help='Check a specific internal ID; may be repeated')
    parser.add_argument('--samples', type=int, choices=range(1, 11), default=2, metavar='1–10',
                        help='Number of distinct cards to check per source (default: 2)')
    parser.add_argument('--query', help='Use a specific query for every selected provider')
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--home-only', action='store_true', help='Check every homepage row of every active provider by default')
    modes.add_argument('--search-only', action='store_true', help='Check search, first three covers and previous search regressions')
    args = parser.parse_args()
    available = modules()
    focus = args.selection == 'focused' or (args.selection is None and not args.home_only)
    selection = set(args.provider) if args.provider else FOCUSED if focus else set()
    if selection - {module['id'] for module in available}:
        parser.error('Unknown provider ID')
    selected = [module for module in available if not selection or module['id'] in selection]
    tools = args.tools.resolve()
    runtime = [tools / item['file'] for item in json.loads(RUNTIME.read_text())]
    libraries = [*runtime, *(tools / filename for filename in LIBRARIES)]
    if any(not path.is_file() for path in libraries):
        parser.error('Fetch the build tools and probe-toolchain.json before running the check')

    if args.home_only:
        # Build each source once with the same content-addressed cache as the speed check.
        cache = ROOT / '.release/search-speed-cache'
        common, [classes], _ = build_cached_sources(ROOT, selected, tools, cache)
        probes = ROOT / 'common/probes'
        harness = compile_group(tools, cache, 'probe', [
            probes / 'android/content/Context.kt',
            probes / 'com/cloudextensions/probes/SiteHealthProbe.kt',
        ], 'com/cloudextensions/probes/SiteHealthProbeKt.class', [common])
        with ThreadPoolExecutor(3) as network:
            sites = list(network.map(
                lambda module: probe(module, [harness, *libraries, common], classes,
                                     args.samples, home_only=True),
                selected,
            ))
        write_report(args, sites)
        return

    with tempfile.TemporaryDirectory(prefix='cloudextensions-check-') as directory:
        work = Path(directory)
        common = work / 'common'
        compile_sources(tools, sorted((ROOT / 'common/kotlin').rglob('*.kt')), common)
        harness = work / 'probe'
        probes = ROOT / 'common/probes'
        compile_sources(tools, [
            probes / 'android/content/Context.kt',
            probes / 'com/cloudextensions/probes/SiteHealthProbe.kt',
        ], harness, [common])

        def compile_provider(module):
            classes = work / module['id']
            compile_sources(tools, sorted((module['folder'] / 'src/main/kotlin').rglob('*.kt')), classes, [common])
            return classes

        results = {}
        with ThreadPoolExecutor(3) as compiler, ThreadPoolExecutor(4) as network:
            compiles = {compiler.submit(compile_provider, module): module for module in selected}
            checks = []
            for compiled in as_completed(compiles):
                module = compiles[compiled]
                checks.append(network.submit(probe, module, [harness, *libraries, common], compiled.result(), args.samples, args.query, args.search_only))
            for checked in as_completed(checks):
                site = checked.result()
                results[site['provider']] = site

    write_report(args, [results[module['id']] for module in selected])


def write_report(args, sites):
    report = {
        'checkedAt': datetime.now(timezone.utc).isoformat(),
        'sampleLimit': args.samples,
        'query': args.query,
        'searchOnly': args.search_only,
        'homeOnly': args.home_only,
        'providers': sites,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    if args.home_only:
        print(summary(report), end='')
    step_summary = os.environ.get('GITHUB_STEP_SUMMARY')
    if step_summary:
        with Path(step_summary).open('a') as output:
            output.write(summary(report))


if __name__ == '__main__':
    main()
