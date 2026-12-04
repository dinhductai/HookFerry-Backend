import unittest

from stackcheck.checks_edge import ENTRYPOINT_LINE
from stackcheck.checks_infra import classify


class EdgeLogTest(unittest.TestCase):
    def test_tells_the_nginx_images_startup_lines_from_access_log_lines(self):
        startup = [
            "/docker-entrypoint.sh: /docker-entrypoint.d/ is not empty, will attempt to perform configuration",
            "/docker-entrypoint.sh: Launching /docker-entrypoint.d/10-listen-on-ipv6-by-default.sh",
            "10-listen-on-ipv6-by-default.sh: info: can not modify /etc/nginx/conf.d/default.conf (read-only file system?)",
            "/docker-entrypoint.sh: Sourcing /docker-entrypoint.d/15-local-resolvers.envsh",
            "/docker-entrypoint.sh: Configuration complete; ready for start up",
        ]
        other = [
            '{"listener":"webhook","route":"webhook","status":200}',
            "POST /hooks/abc HTTP/1.1",
            "2026/12/04 12:00:00 [crit] 1#1: something",
            " /docker-entrypoint.sh: indented",
        ]

        self.assertTrue(all(ENTRYPOINT_LINE.match(line) for line in startup))
        self.assertFalse(any(ENTRYPOINT_LINE.match(line) for line in other))


class IsolationResultTest(unittest.TestCase):
    def test_classifies_each_connection_attempt_by_psqls_answer(self):
        self.assertEqual(classify("0", "1\n"), "allowed")
        self.assertEqual(classify("2", 'FATAL:  permission denied for database "hookferry_delivery"'), "42501")
        self.assertEqual(classify("2", 'FATAL:  password authentication failed for user "ingestion_svc"'), "28P01")
        self.assertEqual(classify("2", "could not translate host name"), "other (exit 2)")
        self.assertEqual(classify("0", ""), "other (exit 0)")


if __name__ == "__main__":
    unittest.main()
