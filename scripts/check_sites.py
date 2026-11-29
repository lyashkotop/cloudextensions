#!/usr/bin/env python3
"""Exercise registered CloudStream providers with the JVM SDK and report counts and statuses."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from statistics import median
import subprocess
import tempfile
from urllib.parse import urlsplit

from build_repository import ROOT, modules
from kotlin_build import LIBRARIES, compile_sources

RUNTIME = ROOT / 'common/tools/probe-toolchain.json'
FOCUSED = {
    'DarknessPorn', 'EPorner', 'HurtSex', 'NoodleMagazine', 'Strip2',
    'ThisVid', 'TubeBDSM', 'TubeSafari',
}
QUERIES = {'en': 'woman', 'ru': 'женщина', 'ja': 'カップル'}
STAGES = {
    'home': 'Home', 'search': 'Search', 'next_page': 'Page 2', 'repeat_search': 'Repeat',
    'empty_search': 'Empty search', 'listing_cover': 'Listing image',
    'detail': 'Details', 'tags': 'Tags', 'recommendations': 'Related', 'detail_cover': 'Detail image', 'video': 'Stream',
}


def proxy_options():
    options = []
    for scheme in ('http', 'https'):
        proxy = urlsplit(os.environ.get(f'{scheme.upper()}_PROXY', os.environ.get(f'{scheme}_proxy', '')))
        if proxy.hostname:
            options += [f'-D{scheme}.proxyHost={proxy.hostname}', f'-D{scheme}.proxyPort={proxy.port or 80}']
    return options


def flow_status(report):
    """A completed JVM process is not evidence that its provider passed."""
    if report['status'] != 'complete':
        return 'incomplete'
    checks = report['checks']
    for stage in ('registration', 'home', 'search', 'next_page', 'repeat_search', 'empty_search'):
        result = checks.get(stage)
        if not result:
            return 'incomplete'
        allowed = {'ok'}
        if stage == 'home' or stage == 'next_page' and checks['search'].get('hasNext') is False:
            allowed.add('not_applicable')
        if result['status'] not in allowed:
            return 'issues'

    plan = checks.get('sample_plan', {})
    if plan.get('status') != 'ok' or not report['samples'] or len(report['samples']) != plan.get('count'):
        return 'incomplete'
    for sample in report['samples']:
        for stage in ('listing_cover', 'detail', 'detail_cover', 'video'):
            result = sample['checks'].get(stage)
            if result is None:
                return 'incomplete'
            if result['status'] != 'ok':
                return 'issues'
    return 'ok'


def probe(module, libraries, classes, sample_count, query=None, search_only=False, quick_speed=False):
    query = query or QUERIES[module['language']]
    mode = ['quick-speed'] if quick_speed else ['search-only'] if search_only else []
    command = [
        'java', *proxy_options(), '-cp', os.pathsep.join(map(str, [*libraries, classes])),
        'com.cloudextensions.probes.SiteHealthProbeKt', module['entryClass'], query, str(sample_count),
        *mode,
    ]
    status = 'probe_error'
    try:
        timeout = 85 if quick_speed else 120 if search_only else 220 + 85 * ((sample_count - 1) // 2)
        process = subprocess.run(command, capture_output=True, timeout=timeout)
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
    report = {'provider': module['id'], 'query': query, 'status': status, 'checks': checks,
              'samples': [{'number': number, 'checks': samples[number]} for number in sorted(samples)]}
    completed = [sample['video']['status'] for sample in samples.values() if 'video' in sample]
    if quick_speed:
        print(module['id'], ' '.join(f'{name}={speed_cell(checks.get(name))}'
                                    for name in ('home', 'search', 'detail', 'listing_cover')), flush=True)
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
    report['flowStatus'] = flow_status(report)
    print(module['id'], f"flow={report['flowStatus']}", ' '.join(f'{name}={row["status"]}' for name, row in checks.items()) or status,
          'video samples:', ','.join(completed) or 'none', flush=True)
    return report


def summary(report):
    if report.get('quickSpeed'):
        lines = ['## CloudStream quick speed check', '',
                 'One JVM SDK pass per source. Detail uses the first eligible search result, or a homepage card when search is empty or unavailable. Image time checks the first bytes of the listing image.', '',
                 '| Source | Home | Search | Details | Listing image |',
                 '| --- | --- | --- | --- | --- |']
        for site in report['providers']:
            checks = site['checks']
            cells = [speed_cell(checks.get(name)) for name in ('home', 'search', 'detail', 'listing_cover')]
            lines.append('| ' + ' | '.join([site['provider'], *cells]) + ' |')
        return '\n'.join(lines) + '\n'
    if report.get('searchOnly'):
        lines = ['## CloudStream search check', '',
                 '| Source | Search | First page | Search time (ms) | Covers | Page 2 | Empty query |',
                 '| --- | --- | --- | --- | --- | --- | --- |']
        for site in report['providers']:
            checks = site['checks']
            search = checks.get('search', {})
            covers = [sample['checks'].get('listing_cover') for sample in site['samples']]
            lines.append('| ' + ' | '.join([
                site['provider'], format_status(search) if search else site['status'],
                str(search.get('count', '—')), str(search.get('ms', '—')),
                f"{sum(cover is not None and cover['status'] == 'ok' for cover in covers)}/{len(covers)}",
                format_status(checks.get('next_page')), format_status(checks.get('empty_search')),
            ]) + ' |')
        return '\n'.join(lines) + '\n'
    lines = [
        '## CloudStream source check', '',
        'JVM SDK probes check HTTP responses and file signatures. A sample requiring Android WebView is marked accordingly.',
        f"Up to {report.get('sampleLimit', 2)} distinct cards per source. Filtered cards are skipped for playback.", '',
        '| Source | Main flow | ' + ' | '.join(STAGES.values()) + ' |',
        '| ' + ' | '.join(['---'] * (len(STAGES) + 2)) + ' |',
    ]
    for site in report['providers']:
        checks = []
        for stage in STAGES:
            rows = [site['checks'][stage]] if stage in site['checks'] else [
                sample['checks'].get(stage) for sample in site['samples']
            ]
            checks.append(' / '.join(format_status(row) for row in rows) or '—')
        lines.append('| ' + ' | '.join([site['provider'], site.get('flowStatus', '—'), *checks]) + ' |')
    lines.extend(['', '| Successful stage | Samples | Median |', '| --- | ---: | ---: |'])
    for stage in ('home', 'search', 'next_page', 'repeat_search', 'empty_search',
                  'listing_cover', 'detail', 'detail_cover', 'video'):
        elapsed = [row['ms'] for site in report['providers']
                   for source in [site, *site['samples']]
                   if (row := source['checks'].get(stage)) and row['status'] == 'ok']
        if elapsed:
            lines.append(f'| {STAGES[stage]} | {len(elapsed)} | {median(elapsed) / 1000:.2f} s |')
    return '\n'.join(lines) + '\n'


def format_status(check):
    if not check:
        return '—'
    status = check['status'].replace('_', ' ')
    return status if check.get('http') is None else f"{status} ({check['http']})"


def speed_cell(check):
    if not check:
        return '—'
    elapsed = f"{check['ms'] / 1000:.2f} s"
    return elapsed if check['status'] == 'ok' else f"{format_status(check)}, {elapsed}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tools', type=Path, default=ROOT / '.tools')
    parser.add_argument('--output', type=Path, default=ROOT / '.release/site-health.json')
    parser.add_argument('--selection', choices=('focused', 'all'), default='focused')
    parser.add_argument('--provider', action='append', help='Check a specific internal ID; may be repeated')
    parser.add_argument('--samples', type=int, choices=range(1, 11), default=2, metavar='1–10',
                        help='Number of distinct cards to check per source (default: 2)')
    parser.add_argument('--query', help='Use a specific query for every selected provider')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--search-only', action='store_true', help='Check search, first three covers and previous search regressions')
    mode.add_argument('--quick-speed', action='store_true', help='Time home, search, card opening and its listing image once per source')
    args = parser.parse_args()
    available = modules()
    selection = set(args.provider) if args.provider else FOCUSED if args.selection == 'focused' else set()
    if selection - {module['id'] for module in available}:
        parser.error('Unknown provider ID')
    selected = [module for module in available if not selection or module['id'] in selection]
    tools = args.tools.resolve()
    runtime = [tools / item['file'] for item in json.loads(RUNTIME.read_text())]
    libraries = [*runtime, *(tools / filename for filename in LIBRARIES)]
    if any(not path.is_file() for path in libraries):
        parser.error('Fetch the build tools and probe-toolchain.json before running the check')

    with tempfile.TemporaryDirectory(prefix='cloudextensions-check-') as directory:
        work = Path(directory)
        common = work / 'common'
        compile_sources(tools, sorted((ROOT / 'common/kotlin').rglob('*.kt')), common)
        harness = work / 'probe'
        compile_sources(tools, [ROOT / 'common/probes' / name for name in ('HostContext.kt', 'SiteHealthProbe.kt')], harness, [common])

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
                checks.append(network.submit(probe, module, [harness, *libraries, common], compiled.result(),
                                             args.samples, args.query, args.search_only, args.quick_speed))
            for checked in as_completed(checks):
                site = checked.result()
                results[site['provider']] = site

    report = {
        'checkedAt': datetime.now(timezone.utc).isoformat(),
        'sampleLimit': args.samples,
        'query': args.query,
        'searchOnly': args.search_only,
        'quickSpeed': args.quick_speed,
        'providers': [results[module['id']] for module in selected],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    step_summary = os.environ.get('GITHUB_STEP_SUMMARY')
    if step_summary:
        with Path(step_summary).open('a') as output:
            output.write(summary(report))


if __name__ == '__main__':
    main()
