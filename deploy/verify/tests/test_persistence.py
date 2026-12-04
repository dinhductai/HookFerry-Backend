import unittest

from stackcheck.checks_persistence import missing_identifiers, row_differences, rows_of_event

EVENT, QUEUED = "e1000000-0000-4000-8000-000000000001", "e2000000-0000-4000-8000-000000000002"
MESSAGE, QUEUED_MESSAGE = "m1000000-0000-4000-8000-000000000001", "m2000000-0000-4000-8000-000000000002"
RUN, QUEUED_RUN = "r1000000-0000-4000-8000-000000000001", "r2000000-0000-4000-8000-000000000002"
HASH, OTHER_HASH = "a" * 64, "b" * 64


def state(queued_delivered: bool = False) -> dict:
    """Rows as persisted_state reads them: table -> {identifier: the row's other values, joined by '|'}."""
    delivery = {
        "hookferry_delivery.event": {EVENT: f"endpoint|cid|t0|t1|42|{HASH}|{HASH}"},
        "hookferry_delivery.processed_message": {MESSAGE: f"{EVENT}|event.accepted"},
        "hookferry_delivery.delivery_run": {RUN: f"{EVENT}|INITIAL|SUCCEEDED|1|t2|t3"},
        "hookferry_delivery.delivery_attempt": {"a1": f"{RUN}|1|SUCCEEDED|200|t2|t3"},
    }
    if queued_delivered:
        delivery["hookferry_delivery.event"][QUEUED] = f"endpoint|cid2|t4|t5|42|{OTHER_HASH}|{OTHER_HASH}"
        delivery["hookferry_delivery.processed_message"][QUEUED_MESSAGE] = f"{QUEUED}|event.accepted"
        delivery["hookferry_delivery.delivery_run"][QUEUED_RUN] = f"{QUEUED}|INITIAL|SUCCEEDED|1|t6|t7"
        delivery["hookferry_delivery.delivery_attempt"]["a2"] = f"{QUEUED_RUN}|1|SUCCEEDED|200|t6|t7"
    return {
        "hookferry_ingestion.intake_event": {EVENT: f"endpoint|cid|t0|42|{HASH}|{HASH}",
                                             QUEUED: f"endpoint|cid2|t4|42|{OTHER_HASH}|{OTHER_HASH}"},
        "hookferry_ingestion.outbox_message": {MESSAGE: f"{EVENT}|DISPATCHED|1|t0|t1",
                                               QUEUED_MESSAGE: f"{QUEUED}|DISPATCHED|1|t4|t5"},
        "rabbitmq.queue": {"delivery.events": "durable=True type=classic"},
        **delivery,
    }


class RowsOfEventTest(unittest.TestCase):
    def test_finds_an_events_rows_in_delivery_by_its_identifiers(self):
        rows = rows_of_event(state(queued_delivered=True), QUEUED, QUEUED_MESSAGE)

        self.assertEqual(rows, {"hookferry_delivery.event": {QUEUED}, "hookferry_delivery.processed_message": {QUEUED_MESSAGE},
                                "hookferry_delivery.delivery_run": {QUEUED_RUN}, "hookferry_delivery.delivery_attempt": {"a2"}})


class MissingIdentifiersTest(unittest.TestCase):
    def test_an_empty_or_partial_read_cannot_pass(self):
        expected = {"hookferry_ingestion.intake_event": {EVENT, QUEUED}, **rows_of_event(state(), EVENT, MESSAGE)}

        self.assertEqual(missing_identifiers(state(), expected), [])
        self.assertIn(f"hookferry_ingestion.intake_event {EVENT}: not found", missing_identifiers({}, expected))
        self.assertIn("hookferry_delivery.delivery_run: no row expected for the event",
                      missing_identifiers({}, rows_of_event({}, EVENT, MESSAGE)))


class RowDifferencesTest(unittest.TestCase):
    def test_the_queued_events_new_rows_in_delivery_are_the_only_change_allowed(self):
        after = state(queued_delivered=True)

        self.assertEqual(row_differences(state(), after, rows_of_event(after, QUEUED, QUEUED_MESSAGE)), [])

    def test_a_gone_or_changed_row_is_reported_by_identifier_without_its_values(self):
        after = state(queued_delivered=True)
        del after["hookferry_delivery.delivery_attempt"]["a1"]
        after["hookferry_ingestion.intake_event"][EVENT] = f"endpoint|cid|t0|42|{HASH}|{OTHER_HASH}"  # body changed
        after["hookferry_ingestion.outbox_message"][QUEUED_MESSAGE] = f"{QUEUED}|DISPATCHED|2|t4|t9"  # republished

        differences = row_differences(state(), after, rows_of_event(after, QUEUED, QUEUED_MESSAGE))

        self.assertEqual(differences, [
            "hookferry_delivery.delivery_attempt a1: gone",
            f"hookferry_ingestion.intake_event {EVENT}: changed",
            f"hookferry_ingestion.outbox_message {QUEUED_MESSAGE}: changed",
        ])
        self.assertNotIn(OTHER_HASH, " ".join(differences))

    def test_any_other_new_row_is_reported(self):
        after = state(queued_delivered=True)
        after["hookferry_delivery.delivery_run"]["r3"] = f"{EVENT}|INITIAL|QUEUED|0|t8|"  # a second run for the event
        after["rabbitmq.queue"]["stray"] = "durable=False type=classic messages=0"

        differences = row_differences(state(), after, rows_of_event(state(queued_delivered=True), QUEUED, QUEUED_MESSAGE))

        self.assertEqual(differences, ["hookferry_delivery.delivery_run r3: added", "rabbitmq.queue stray: added"])


if __name__ == "__main__":
    unittest.main()
