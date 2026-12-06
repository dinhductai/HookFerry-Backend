import unittest

from stackcheck.checks_login import PLACEHOLDER_SESSION


class PlaceholderSessionTest(unittest.TestCase):
    def test_finds_the_spikes_placeholder_session_as_built(self):
        for code in ('session:{username:"spike",roles:[]}', "session: { username: 'spike', roles: [] }",
                     "username:`spike`"):
            with self.subTest(code=code):
                self.assertIsNotNone(PLACEHOLDER_SESSION.search(code))

    def test_ignores_the_real_session_and_other_mentions(self):
        for code in ("session:{username:t.username,roles:t.roles}", 'name:"spike"', "username:spikes"):
            with self.subTest(code=code):
                self.assertIsNone(PLACEHOLDER_SESSION.search(code))


if __name__ == "__main__":
    unittest.main()
