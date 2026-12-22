import unittest

from stackcheck.memory import mebibytes


class MebibytesTest(unittest.TestCase):
    def test_reads_the_used_part_in_any_unit(self):
        self.assertAlmostEqual(mebibytes("215.3MiB / 512MiB"), 215.3)
        self.assertAlmostEqual(mebibytes("1.5GiB / 7.6GiB"), 1536)
        self.assertAlmostEqual(mebibytes("512KiB / 64MiB"), 0.5)
        self.assertAlmostEqual(mebibytes("0B / 0B"), 0)


if __name__ == "__main__":
    unittest.main()
