import unittest

from types import SimpleNamespace

from stackcheck.checks_login import OPERATIONS_CANCELS_ON_REFUSAL, PLACEHOLDER_SESSION, SHELL_RECHECKS_ON_VISIBLE, scripts_of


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


class SessionScopedDataTest(unittest.TestCase):
    def test_finds_the_m1_4_code_as_built(self):
        self.assertIsNotNone(SHELL_RECHECKS_ON_VISIBLE.search(
            "return document.addEventListener(`visibilitychange`,e),()=>{"))
        self.assertIsNotNone(OPERATIONS_CANCELS_ON_REFUSAL.search(
            "i.cancelQueries(void 0,{revert:!1}).then(()=>{ia(r,a)})"))
        self.assertIsNotNone(OPERATIONS_CANCELS_ON_REFUSAL.search(
            "client.cancelQueries(undefined, { revert: false })"))

    def test_ignores_other_listeners_and_a_reverting_cancel(self):
        self.assertIsNone(SHELL_RECHECKS_ON_VISIBLE.search('addEventListener("focus",e)'))
        self.assertIsNone(OPERATIONS_CANCELS_ON_REFUSAL.search("i.cancelQueries({queryKey:t})"))
        self.assertIsNone(OPERATIONS_CANCELS_ON_REFUSAL.search("i.cancelQueries(void 0,{revert:!0})"))


class ScriptsOfTest(unittest.TestCase):
    def test_follows_chunks_named_beside_each_other_once_each(self):
        files = {
            "/apps/operations/assets/index-1.js": 'import{t}from"./App-2.js";import"./index-1.js"',
            "/apps/operations/assets/App-2.js": "cancelQueries(void 0,{revert:!1})",
        }
        asked = []

        def page(target):
            asked.append(target)
            return SimpleNamespace(body=files.get(target, "").encode())

        code = scripts_of(page, 'import("./assets/index-1.js")', "/apps/operations/")

        self.assertIsNotNone(OPERATIONS_CANCELS_ON_REFUSAL.search(code))
        self.assertEqual(sorted(asked), sorted(files))


if __name__ == "__main__":
    unittest.main()
