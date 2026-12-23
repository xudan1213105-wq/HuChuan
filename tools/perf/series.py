"""Compare only complete, matching, verified synthetic loopback runs."""
from statistics import median


class InvalidRun(RuntimeError):
    """A safe-to-report validation failure with no private paths or test codes."""


def check(ok, reason):
    if not ok:
        raise InvalidRun(reason)


def spread(values):
    mid = median(values)
    lo, hi = min(values), max(values)
    return {'min': lo, 'median': round(mid, 4), 'max': hi,
            'range_over_median_pct': round(100 * (hi - lo) / mid, 2)}


def compare(pairs, hashes, measure, emit):
    """Stop on the first bad run; never discard a pair to improve a score."""
    check(pairs >= 5, 'need at least five pairs')
    emit({'event': 'plan', 'mode': 'loopback-only', 'pairs': pairs, 'exe_sha256': hashes,
          'comparison': 'A/A' if hashes['A'] == hashes['B'] else 'A/B'})
    manifests = {}
    samples = {}
    for pair in range(1, pairs + 1):
        for arm in ('AB' if pair % 2 else 'BA'):
            tag = {'pair': pair, 'arm': arm}
            emit({'event': 'start', **tag})
            rows = measure(arm)
            emit({'event': 'sample', **tag, 'exe_sha256': hashes[arm], 'batches': rows})
            check([r['dataset'] for r in rows] == ['warmup', 'large', 'small'], 'incomplete profile')
            for row in rows:
                label = row['dataset']
                count = row['count']
                manifest = (count, row['bytes_per_direction'], row['manifest_hash'])
                check(manifest == manifests.setdefault(label, manifest), 'dataset changed: ' + label)
                check(count > 0 and row['verified_SHA256_each_direction'] == count,
                      'incomplete verification: ' + label)
                if label == 'warmup':
                    continue
                for direction in ('client_to_windows', 'windows_to_client'):
                    for metric in ('elapsed_ms', 'MiB_per_sec'):
                        value = row[direction][metric]
                        check(value > 0, 'invalid timing or rate')
                        samples.setdefault((label, direction, metric), {'A': [], 'B': []})[arm].append(value)

    stats = []
    for (label, direction, metric), arms in samples.items():
        a, b = arms['A'], arms['B']
        stats.append({'dataset': label, 'direction': direction, 'metric': metric,
                      'A': spread(a), 'B': spread(b),
                      'median_paired_change_pct': round(median(100 * (y / x - 1)
                                                               for x, y in zip(a, b)), 2)})
    noisy = any(s[arm]['range_over_median_pct'] > 10 for s in stats for arm in ('A', 'B'))
    emit({'event': 'complete', 'pairs': pairs, 'repeat_for_variability': noisy, 'stats': stats})
