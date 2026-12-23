"""No application, files, or HTTP required: exercise only the comparison math."""
import unittest

from series import compare, InvalidRun


def rows(ms=10):
    def measurement(value):
        return {'elapsed_ms': value, 'MiB_per_sec': 100 / value}
    return [dict(dataset=name, count=n, bytes_per_direction=n * size, manifest_hash=name,
                 verified_SHA256_each_direction=n, client_to_windows=measurement(ms * scale),
                 windows_to_client=measurement(ms * scale * 2))
            for scale, (name, n, size) in enumerate(
                [('warmup', 1, 1 << 20), ('large', 1, 256 << 20), ('small', 100, 64 << 10)], 1)]


class SeriesTest(unittest.TestCase):
    def test_crossover_and_summary(self):
        log, order = [], []
        def measure(arm):
            order.append(arm)
            return rows((1 + order.count(arm)) * (1 if arm == 'A' else 2))
        compare(5, {'A': 'old', 'B': 'new'}, measure, log.append)
        self.assertEqual(''.join(order), 'ABBAABBAAB')
        self.assertEqual(len(log[-1]['stats']), 8)  # 2 profiles x 2 directions x 2 metrics
        self.assertTrue(log[-1]['repeat_for_variability'])
        sample = log[-1]['stats'][0]
        self.assertEqual((sample['dataset'], sample['direction'], sample['metric']),
                         ('large', 'client_to_windows', 'elapsed_ms'))
        self.assertEqual(sample['A'], {'min': 4, 'median': 8, 'max': 12, 'range_over_median_pct': 100})
        self.assertEqual(sample['median_paired_change_pct'], 100)
        self.assertEqual(log[-1]['stats'][1]['median_paired_change_pct'], -50)

    def test_control_and_pair_count(self):
        log = []
        hashes = {'A': 'same', 'B': 'same'}
        with self.assertRaises(InvalidRun):
            compare(4, hashes, lambda _: rows(), log.append)
        self.assertEqual(log, [])
        compare(6, hashes, lambda _: rows(), log.append)
        self.assertEqual(log[0]['comparison'], 'A/A')
        self.assertFalse(log[-1]['repeat_for_variability'])
        self.assertEqual(log[-1]['pairs'], 6)

    def test_no_summary_if_incomplete_or_changed(self):
        for field, bad in [('manifest_hash', 'changed'), ('verified_SHA256_each_direction', 0),
                           ('bytes_per_direction', 1), ('dataset', 'smoke')]:
            with self.subTest(field=field):
                log = []
                def measure(arm):
                    result = rows()
                    if arm == 'B':
                        result[1][field] = bad
                    return result
                with self.assertRaises(InvalidRun):
                    compare(5, {'A': 'old', 'B': 'new'}, measure, log.append)
                self.assertNotIn('complete', [row['event'] for row in log])


if __name__ == '__main__':
    unittest.main()
