import unittest

from stackcheck.checks_edge import ENTRYPOINT_LINE, resolved_addresses
from stackcheck.checks_infra import classify
from stackcheck.checks_outages import _delivery_down, run_lengths
from stackcheck.context import status_line
from stackcheck.httpraw import Response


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


class NameLookupTest(unittest.TestCase):
    """BusyBox nslookup's output in the pinned Nginx image, recorded on Docker Desktop on 4 Dec 2026."""

    SERVER = "Server:\t\t127.0.0.11\nAddress:\t127.0.0.11:53\n\n"

    def test_no_record_and_nxdomain_both_mean_not_resolved_whatever_the_exit_status(self):
        no_answer = self.SERVER + "Non-authoritative answer:\n\n*** Can't find postgres: No answer\n\n"  # exit 0
        nxdomain = self.SERVER + "Non-authoritative answer:\n\n** server can't find postgres: NXDOMAIN\n\n"  # exit 1

        self.assertEqual(resolved_addresses(no_answer), [])
        self.assertEqual(resolved_addresses(nxdomain), [])

    def test_a_name_that_resolves_gives_its_address_not_the_servers(self):
        found = self.SERVER + "Non-authoritative answer:\n\nNon-authoritative answer:\nName:\tpostgres\nAddress: 172.20.0.2\n\n"

        self.assertEqual(resolved_addresses(found), ["172.20.0.2"])

    def test_an_output_without_an_answer_section_still_shows_the_address(self):
        self.assertEqual(resolved_addresses(self.SERVER + "Name:\tpostgres\nAddress: fd00::53\n"), ["fd00::53"])


class IsolationResultTest(unittest.TestCase):
    def test_classifies_each_connection_attempt_by_psqls_answer(self):
        self.assertEqual(classify("0", "1\n"), "allowed")
        self.assertEqual(classify("2", 'FATAL:  permission denied for database "hookferry_delivery"'), "42501")
        self.assertEqual(classify("2", 'FATAL:  password authentication failed for user "ingestion_svc"'), "28P01")
        self.assertEqual(classify("2", "could not translate host name"), "other (exit 2)")
        self.assertEqual(classify("0", ""), "other (exit 0)")


class DeliveryDownTest(unittest.TestCase):
    """With Delivery stopped, the BFF answers, not the edge: the same Problem Details type, with a correlation ID."""

    PROBLEM = [("content-type", "application/problem+json")]

    def test_the_bffs_502_or_504_with_the_echoed_correlation_id(self):
        for status, kind in ((502, "upstream-unavailable"), (504, "upstream-timeout")):
            body = ('{"type":"urn:hookferry:problem:%s","status":%d,"correlationId":"c-1"}' % (kind, status)).encode()
            response = Response(status, self.PROBLEM + [("x-correlation-id", "c-1")], body)

            self.assertTrue(_delivery_down(response), status)

    def test_not_the_edges_own_502_which_has_no_correlation_id(self):
        body = b'{"type":"urn:hookferry:problem:upstream-unavailable","title":"Bad Gateway","status":502}'

        self.assertFalse(_delivery_down(Response(502, self.PROBLEM, body)))

    def test_not_a_correlation_id_other_than_the_echoed_one(self):
        body = b'{"type":"urn:hookferry:problem:upstream-unavailable","status":502,"correlationId":"c-2"}'

        self.assertFalse(_delivery_down(Response(502, self.PROBLEM + [("x-correlation-id", "c-1")], body)))


class TcpAnswerTest(unittest.TestCase):
    """E7 and D8 send a GET with nc: only an HTTP status line proves a TCP connection."""

    def test_any_status_line_is_an_answer(self):
        self.assertEqual(status_line("HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n{}"), "HTTP/1.1 200")
        self.assertEqual(status_line("HTTP/1.1 404 Not Found\r\n\r\n"), "HTTP/1.1 404 Not Found")

    def test_no_output_or_an_error_message_is_no_answer(self):
        for output in ("", "\n", "nc: can't connect to remote host (172.18.0.5): Connection refused", "HTTP/2 200",
                       "HTTP/1.1 2000", "xHTTP/1.1 200"):
            self.assertEqual(status_line(output), "", output)


class RunLengthsTest(unittest.TestCase):
    def test_counts_repeats_in_the_order_seen(self):
        self.assertEqual(run_lengths([502, 502, 502, 504, 502, 200]), "502 x3, 504, 502, 200")
        self.assertEqual(run_lengths([200]), "200")
        self.assertEqual(run_lengths([]), "")


if __name__ == "__main__":
    unittest.main()
