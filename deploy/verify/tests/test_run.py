import json
import tempfile
import unittest
from datetime import datetime, timezone
from pathlib import Path

from stackcheck.docker import Completed
from stackcheck.run import (
    LABEL, LockHeld, acquire_locks, cleanup, compare_snapshots, held_locks, image_ref, lock_paths, new_run_id,
    override_document, project_name, release_locks, snapshot, validate_run_id,
)
from stackcheck.settings import Settings

RUN = "20261205t101500-3fa9c2"
OTHER_RUN = "20261205t101500-000000"
PROJECT = f"hookferry-verify-{RUN}"


class FakeDocker:
    """Answers the listing commands from a fixed set of resources and records every other command."""

    def __init__(self, containers=(), volumes=(), networks=(), images=()):
        self.containers, self.volumes, self.networks, self.images = list(containers), list(volumes), list(networks), list(images)
        self.commands = []

    def run(self, args, check=True, **_):
        args = list(args)
        if args[:2] == ["ps", "-a"]:
            return Completed(0, "\n".join(c["id"] for c in self.containers), "")
        if args[:2] == ["volume", "ls"]:
            return Completed(0, "\n".join(v["name"] for v in self.volumes), "")
        if args[:2] == ["network", "ls"]:
            return Completed(0, "\n".join(n["id"] for n in self.networks), "")
        if args[:2] == ["image", "ls"]:
            return Completed(0, "\n".join(i["id"] for i in self.images), "")
        if args[:2] == ["container", "inspect"]:
            return Completed(0, "\n".join("\t".join(json.dumps(v) for v in (
                c["id"], "/" + c["name"], "sha256:img", "running", "2026-12-05T10:00:00Z", 0, c["labels"]))
                for c in self.containers), "")
        if args[:2] == ["volume", "inspect"]:
            return Completed(0, "\n".join("\t".join(json.dumps(v) for v in (v["name"], "2026-12-05", v["labels"]))
                                          for v in self.volumes), "")
        if args[:2] == ["network", "inspect"]:
            return Completed(0, "\n".join("\t".join(json.dumps(v) for v in (
                n["id"], n["name"], [{"Subnet": "172.18.0.0/16"}], n["labels"])) for n in self.networks), "")
        if args[:2] == ["image", "inspect"]:
            return Completed(0, "\n".join("\t".join(json.dumps(v) for v in (
                i["id"], i["tags"], i.get("digests", []), i["labels"])) for i in self.images), "")
        self.commands.append(args)
        return Completed(0, "", "")

    def describe_failure(self, args, result):
        return "failed"


def owners_stack_and_one_run():
    return FakeDocker(
        containers=[
            {"id": "c-owner", "name": "hookferry-postgres-1", "labels": {"com.docker.compose.project": "hookferry"}},
            {"id": "c-other-run", "name": f"hookferry-verify-{OTHER_RUN}-postgres-1", "labels": {LABEL: OTHER_RUN}},
            {"id": "c-run", "name": f"{PROJECT}-postgres-1", "labels": {LABEL: RUN}},
            {"id": "c-probe", "name": f"{PROJECT}-probe-1", "labels": {LABEL: RUN}},
        ],
        volumes=[
            {"name": "hookferry_postgres-data", "labels": {"com.docker.compose.project": "hookferry"}},
            {"name": f"{PROJECT}_postgres-data", "labels": {LABEL: RUN}},
        ],
        networks=[
            {"id": "n-owner", "name": "hookferry_default", "labels": {}},
            {"id": "n-run", "name": f"{PROJECT}_edge", "labels": {LABEL: RUN}},
        ],
        images=[
            {"id": "sha256:owner", "tags": ["hookferry-shell:local"], "labels": {}},
            {"id": "sha256:shared", "tags": [image_ref("delivery", RUN), "hookferry-delivery:mine"], "labels": {LABEL: RUN}},
            {"id": "sha256:run", "tags": [image_ref("shell", RUN)], "labels": {LABEL: RUN}},
            {"id": "sha256:other", "tags": [image_ref("shell", OTHER_RUN)], "labels": {LABEL: OTHER_RUN}},
        ],
    )


class IdentityTest(unittest.TestCase):
    def test_run_ids_name_the_time_and_six_random_hex_characters(self):
        run_id = new_run_id(datetime(2026, 12, 5, 10, 15, 0, tzinfo=timezone.utc))

        self.assertRegex(run_id, r"^20261205t101500-[0-9a-f]{6}$")
        self.assertEqual(project_name(run_id), f"hookferry-verify-{run_id}")

    def test_refuses_anything_that_is_not_a_run_id(self):
        for value in ("", "hookferry", "20261205t101500-3fa9c2 --all", "../x", "20261205T101500-3fa9c2"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                validate_run_id(value)

    def test_the_override_labels_every_container_volume_network_and_built_image(self):
        document = override_document(RUN, ["postgres", "delivery-service"], ["delivery-service"])

        self.assertEqual(document["services"]["postgres"], {"labels": {LABEL: RUN}})
        self.assertEqual(document["services"]["delivery-service"]["build"], {"labels": {LABEL: RUN}})
        self.assertEqual(set(document["volumes"]), {"postgres-data", "rabbitmq-data"})
        self.assertEqual(set(document["networks"]), {"default", "edge"})


class LockTest(unittest.TestCase):
    def test_a_second_run_with_the_same_ports_is_refused_before_it_creates_anything(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = lock_paths(Settings.parse(), Path(directory))
            acquire_locks(paths, RUN)

            with self.assertRaises(LockHeld) as raised:
                acquire_locks(paths, OTHER_RUN)

            self.assertEqual(raised.exception.holder, RUN)
            self.assertEqual({holder for _, holder in held_locks(paths)}, {RUN})

    def test_runs_on_other_ports_and_subnets_do_not_block_each_other(self):
        with tempfile.TemporaryDirectory() as directory:
            acquire_locks(lock_paths(Settings.parse(), Path(directory)), RUN)

            acquire_locks(lock_paths(Settings.parse(32200, "172.31.252.16/28"), Path(directory)), OTHER_RUN)

    def test_a_run_releases_only_its_own_locks(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = lock_paths(Settings.parse(), Path(directory))
            acquire_locks(paths, RUN)

            release_locks(paths, OTHER_RUN)
            self.assertEqual(len(held_locks(paths)), len(paths))
            release_locks(paths, RUN)
            self.assertEqual(held_locks(paths), [])


class CleanupTest(unittest.TestCase):
    def test_removes_only_what_carries_the_runs_label(self):
        docker = owners_stack_and_one_run()

        result = cleanup(docker, RUN)

        self.assertEqual(result.failures, [])
        self.assertEqual(docker.commands, [
            ["rm", "-f", "-v", "c-run"],
            ["rm", "-f", "-v", "c-probe"],
            ["volume", "rm", f"{PROJECT}_postgres-data"],
            ["network", "rm", "n-run"],
            ["image", "rm", image_ref("delivery", RUN)],
            ["image", "rm", image_ref("shell", RUN)],
        ])

    def test_reports_but_never_removes_a_resource_found_by_name_without_the_runs_label(self):
        docker = owners_stack_and_one_run()
        docker.volumes.append({"name": f"{PROJECT}_stray", "labels": {}})

        result = cleanup(docker, RUN)

        self.assertNotIn(["volume", "rm", f"{PROJECT}_stray"], docker.commands)
        self.assertEqual(result.failures, [f"not removed, no run label: volume {PROJECT}_stray"])

    def test_never_removes_an_image_by_id_while_another_tag_keeps_it(self):
        docker = owners_stack_and_one_run()

        cleanup(docker, RUN)

        self.assertNotIn(["image", "rm", "sha256:shared"], docker.commands)
        self.assertNotIn(["image", "rm", "hookferry-delivery:mine"], docker.commands)


class SnapshotTest(unittest.TestCase):
    def setUp(self):
        from stackcheck.run import list_resources

        self.before = snapshot(list_resources(owners_stack_and_one_run()), RUN)

    def test_leaves_out_the_runs_own_resources(self):
        self.assertEqual(set(self.before["containers"]), {"c-owner", "c-other-run"})
        self.assertEqual(set(self.before["images"]), {"sha256:owner", "sha256:other"})

    def test_reports_a_removed_or_changed_resource_of_someone_else(self):
        after = json.loads(json.dumps(self.before))
        del after["volumes"]["hookferry_postgres-data"]
        after["containers"]["c-owner"]["started_at"] = "2026-12-05T11:00:00Z"

        difference = compare_snapshots(self.before, after, set())

        self.assertEqual(sorted(difference.changed), ["changed (started_at): container hookferry-postgres-1",
                                                      "removed: volume hookferry_postgres-data"])

    def test_tells_a_pulled_pinned_base_image_from_anything_else_added(self):
        after = json.loads(json.dumps(self.before))
        after["images"]["sha256:base"] = {"tags": ["postgres:18"], "_label": "image base", "_digests": ["postgres@sha256:aa"]}
        after["networks"]["n-new"] = {"name": "stray", "subnets": [], "_label": "network stray", "_digests": []}

        difference = compare_snapshots(self.before, after, {"sha256:aa"})

        self.assertEqual((difference.changed, difference.added, difference.pulled), ([], ["network stray"], ["image base"]))

    def test_another_runs_resources_coming_and_going_are_not_counted_as_changes(self):
        later = owners_stack_and_one_run()
        later.containers = [c for c in later.containers if c["id"] != "c-other-run"]
        later.volumes.append({"name": "hookferry-verify-20261205t101600-aaaaaa_rabbitmq-data", "labels": {}})
        later.images.append({"id": "sha256:third", "tags": [image_ref("shell", "20261205t101600-aaaaaa")], "labels": {}})
        from stackcheck.run import list_resources

        difference = compare_snapshots(self.before, snapshot(list_resources(later), RUN), set())

        self.assertEqual((difference.changed, difference.added), ([], []))
        self.assertEqual(len(difference.other_runs), 3)

    def test_a_resource_removed_between_listing_and_inspection_is_left_out(self):
        class Racing(FakeDocker):
            def run(self, args, check=True, **kwargs):
                result = super().run(args, check, **kwargs)
                if list(args[:2]) == ["volume", "inspect"]:
                    return Completed(1, result.stdout, "Error response from daemon: get gone: no such volume")
                return result

        from stackcheck.run import list_resources

        volumes = list_resources(Racing(volumes=[{"name": "kept", "labels": {}}]))["volumes"]

        self.assertEqual([v["name"] for v in volumes], ["kept"])

    def test_any_other_inspection_failure_stops_the_listing(self):
        class Broken(FakeDocker):
            def run(self, args, check=True, **kwargs):
                if list(args[:2]) == ["volume", "inspect"]:
                    return Completed(1, "", "Cannot connect to the Docker daemon")
                return super().run(args, check, **kwargs)

        from stackcheck.docker import DockerError
        from stackcheck.run import list_resources

        with self.assertRaises(DockerError):
            list_resources(Broken(volumes=[{"name": "kept", "labels": {}}]))


if __name__ == "__main__":
    unittest.main()
