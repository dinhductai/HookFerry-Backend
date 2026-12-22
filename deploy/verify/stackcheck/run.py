"""One run's identity, its Compose project, and the resources it owns.

Ownership is explicit: everything a run creates carries the label io.github.dinhductai.hookferry.verify=<run ID>
(containers, volumes, networks and images), and its names carry the run ID. Cleanup removes only what carries that
label, so it can never remove a resource of another project or of another run, even after a crash. It also needs the
run's lock, which the process working on the run holds until it ends, so a run that is still working is never cleaned
up under it.
"""

import json
import os
import re
import secrets
import shutil
import tempfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterable, Optional

from .docker import Docker, DockerError
from .settings import Settings

LABEL = "io.github.dinhductai.hookferry.verify"
COMPOSE_PROJECT_LABEL = "com.docker.compose.project"
PROJECT_PREFIX = "hookferry-verify-"
RUN_ID_PATTERN = re.compile(r"^\d{8}t\d{6}-[0-9a-f]{6}$")  # Compose project names are lower case
APP_IMAGES = ("management", "ingestion", "delivery", "bff", "shell", "operations", "management-ui", "keycloak",
              "discovery")
STOP_TIMEOUT_SECONDS = 70  # the services' 60 s grace period, plus a margin


def new_run_id(now: Optional[datetime] = None) -> str:
    now = now or datetime.now(timezone.utc)
    return f"{now:%Y%m%dt%H%M%S}-{secrets.token_hex(3)}"


def validate_run_id(run_id: str) -> str:
    if not RUN_ID_PATTERN.match(run_id):
        raise ValueError(f"not a run ID (expected like 20261205t101500-3fa9c2): {run_id!r}")
    return run_id


def project_name(run_id: str) -> str:
    return PROJECT_PREFIX + validate_run_id(run_id)


def image_ref(app: str, run_id: str) -> str:
    return f"hookferry-{app}:verify-{run_id}"


def image_variables(run_id: str) -> dict[str, str]:
    return {f"HOOKFERRY_{app.upper().replace('-', '_')}_IMAGE": image_ref(app, run_id) for app in APP_IMAGES}


# Every named volume, the observability profile's included (M1-10), so cleanup finds each by the run's label.
VOLUMES = ("postgres-data", "rabbitmq-data", "alloy-data", "loki-data", "prometheus-data", "grafana-data")

# The discovery profile's registry (M1-11): built with the services, started only by its own phase.
DISCOVERY_SERVER = "discovery-server"

# The observability profile's services (M1-10): started only by its own phase.
OBSERVABILITY_SERVICES = ("alloy", "loki", "prometheus", "grafana")


def override_document(run_id: str, services: Iterable[str], built: Iterable[str]) -> dict:
    """A Compose file that labels every container, volume, network and built image of the project with the run ID."""
    labels = {LABEL: run_id}
    service_entries = {}
    for service in services:
        entry: dict = {"labels": labels}
        if service in built:
            entry["build"] = {"labels": labels}
        service_entries[service] = entry
    return {
        "services": service_entries,
        "volumes": {volume: {"labels": labels} for volume in VOLUMES},
        "networks": {"default": {"labels": labels}, "edge": {"labels": labels}},
    }


# --------------------------------------------------------------------------------------------------------------------
# Lock files: a second run that would use the same ports or subnet refuses before it creates anything.


def lock_paths(settings: Settings, directory: Optional[Path] = None) -> list[Path]:
    directory = directory or Path(tempfile.gettempdir())
    subnet = str(settings.edge_subnet).replace(".", "-").replace("/", "_")
    paths = [directory / f"hookferry-verify-port-{port}.lock" for port in settings.ports.values()]
    paths.append(directory / f"hookferry-verify-subnet-{subnet}.lock")
    return paths


class LockHeld(Exception):
    def __init__(self, path: Path, holder: str):
        self.path, self.holder = path, holder
        super().__init__(
            f"{path.name} is held by run {holder}; if that run is gone, run: verify_stack.py cleanup --run-id {holder}"
        )


def acquire_locks(paths: list[Path], run_id: str) -> None:
    acquired = []
    try:
        for path in paths:
            try:
                descriptor = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            except FileExistsError:
                raise LockHeld(path, _read(path) or "unknown") from None
            with os.fdopen(descriptor, "w", encoding="utf-8") as lock:
                lock.write(run_id)
            acquired.append(path)
    except BaseException:
        release_locks(acquired, run_id)
        raise


def held_locks(paths: list[Path]) -> list[tuple[Path, str]]:
    return [(path, _read(path)) for path in paths if path.exists()]


def release_locks(paths: Iterable[Path], run_id: str) -> None:
    for path in paths:
        try:
            if path.read_text(encoding="utf-8").strip() == run_id:
                path.unlink()
        except FileNotFoundError:
            pass


class RunLock:
    """Held by the process working on a run, from its start to its end, and by 'cleanup' while it removes the run's
    resources. The operating system releases it when that process ends, even on SIGKILL or a crash, so a run that is
    gone never blocks its own cleanup, and a run that is still working is never cleaned up under it. After a --keep
    run, nothing holds it: the stack is the user's to inspect until they run cleanup."""

    def __init__(self, run_id: str, directory: Optional[Path] = None):
        self.run_id = validate_run_id(run_id)
        self.path = (directory or Path(tempfile.gettempdir())) / f"hookferry-verify-{run_id}.active"
        self._file = None

    @property
    def held(self) -> bool:
        return self._file is not None

    def acquire(self) -> bool:
        """False, at once, when another process holds it."""
        file = os.fdopen(os.open(self.path, os.O_RDWR | os.O_CREAT, 0o600), "r+b")
        try:
            _lock_file(file, unlock=False)
        except OSError:
            file.close()
            return False
        self._file = file
        return True

    def release(self) -> None:
        if self._file is None:
            return
        try:
            _lock_file(self._file, unlock=True)
        finally:
            self._file.close()
            self._file = None
        try:
            self.path.unlink()
        except OSError:
            pass  # on Windows, while another process has it open; an empty file, never read


def _lock_file(file, unlock: bool) -> None:
    if os.name == "nt":
        import msvcrt

        file.seek(0)
        msvcrt.locking(file.fileno(), msvcrt.LK_UNLCK if unlock else msvcrt.LK_NBLCK, 1)
    else:
        import fcntl

        fcntl.flock(file.fileno(), fcntl.LOCK_UN if unlock else fcntl.LOCK_EX | fcntl.LOCK_NB)


def locks_of_run(run_id: str, directory: Optional[Path] = None) -> list[Path]:
    directory = directory or Path(tempfile.gettempdir())
    return [path for path in directory.glob("hookferry-verify-*.lock") if _read(path) == run_id]


def state_directories(run_id: str, directory: Optional[Path] = None) -> list[Path]:
    directory = directory or Path(tempfile.gettempdir())
    return sorted(directory.glob(f"hookferry-verify-{validate_run_id(run_id)}-*"))


def _read(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8").strip()
    except OSError:
        return ""


# --------------------------------------------------------------------------------------------------------------------
# Listing resources without reading anyone's configuration values: only IDs, names, states, labels and digests.

_CONTAINER_FORMAT = (
    "{{json .Id}}\t{{json .Name}}\t{{json .Image}}\t{{json .State.Status}}\t{{json .State.StartedAt}}\t"
    "{{json .RestartCount}}\t{{json .Config.Labels}}"
)
_VOLUME_FORMAT = "{{json .Name}}\t{{json .CreatedAt}}\t{{json .Labels}}"
_NETWORK_FORMAT = "{{json .Id}}\t{{json .Name}}\t{{json .IPAM.Config}}\t{{json .Labels}}"
_IMAGE_FORMAT = "{{json .Id}}\t{{json .RepoTags}}\t{{json .RepoDigests}}\t{{json .Config.Labels}}"


def _rows(docker: Docker, list_args: list[str], inspect_args: list[str], fmt: str) -> list[list]:
    names = docker.run(list_args).stdout.split()
    if not names:
        return []
    result = docker.run([*inspect_args, "--format", fmt, *sorted(set(names))], check=False)
    # Another run may remove a resource between the listing and the inspection; inspect still prints the others.
    errors = [line for line in result.stderr.splitlines() if line.strip()]
    if result.returncode != 0 and not all("no such" in line.lower() for line in errors):
        raise DockerError(docker.describe_failure(inspect_args, result))
    return [[json.loads(column) for column in line.split("\t")] for line in result.stdout.splitlines() if line.strip()]


def list_resources(docker: Docker) -> dict[str, list[dict]]:
    containers = [
        {"id": r[0], "name": r[1].lstrip("/"), "image": r[2], "status": r[3], "started_at": r[4],
         "restarts": r[5], "labels": r[6] or {}}
        for r in _rows(docker, ["ps", "-a", "-q", "--no-trunc"], ["container", "inspect"], _CONTAINER_FORMAT)
    ]
    volumes = [
        {"name": r[0], "created_at": r[1], "labels": r[2] or {}}
        for r in _rows(docker, ["volume", "ls", "-q"], ["volume", "inspect"], _VOLUME_FORMAT)
    ]
    networks = [
        {"id": r[0], "name": r[1], "subnets": sorted(c.get("Subnet", "") for c in (r[2] or [])), "labels": r[3] or {}}
        for r in _rows(docker, ["network", "ls", "-q", "--no-trunc"], ["network", "inspect"], _NETWORK_FORMAT)
    ]
    images = [
        {"id": r[0], "tags": sorted(r[1] or []), "digests": sorted(r[2] or []), "labels": r[3] or {}}
        for r in _rows(docker, ["image", "ls", "-q", "--no-trunc"], ["image", "inspect"], _IMAGE_FORMAT)
    ]
    return {"containers": containers, "volumes": volumes, "networks": networks, "images": images}


def is_owned(kind: str, resource: dict, run_id: str) -> bool:
    """True for a resource of this run: by label, by the project's name, or by an image tag with the run ID."""
    project = project_name(run_id)
    labels = resource.get("labels") or {}
    if labels.get(LABEL) == run_id or labels.get(COMPOSE_PROJECT_LABEL) == project:
        return True
    if kind == "images":
        return any(tag.endswith(f":verify-{run_id}") for tag in resource["tags"])
    return resource["name"].startswith(project)


def owned_resources(resources: dict[str, list[dict]], run_id: str) -> dict[str, list[dict]]:
    return {kind: [r for r in items if is_owned(kind, r, run_id)] for kind, items in resources.items()}


def describe(kind: str, resource: dict) -> str:
    if kind == "images":
        return f"image {resource['id'][7:19]} {','.join(resource['tags']) or '<untagged>'}"
    return f"{kind[:-1]} {resource['name']}"


# --------------------------------------------------------------------------------------------------------------------
# Snapshots of everything the run does not own, compared after cleanup.

_KEYS = {"containers": "id", "volumes": "name", "networks": "id", "images": "id"}
_COMPARED = {
    "containers": ("name", "image", "status", "started_at", "restarts"),
    "volumes": ("created_at",),
    "networks": ("name", "subnets"),
    "images": ("tags",),
}


def is_other_run(kind: str, resource: dict, run_id: str) -> bool:
    """True for a resource of another verification run, which that run creates and removes while this one runs."""
    labels = resource.get("labels") or {}
    if labels.get(LABEL, run_id) != run_id or labels.get(COMPOSE_PROJECT_LABEL, "").startswith(PROJECT_PREFIX):
        return True
    if kind == "images":
        return any(":verify-" in tag for tag in resource["tags"])
    return resource["name"].startswith(PROJECT_PREFIX)


def snapshot(resources: dict[str, list[dict]], run_id: str) -> dict[str, dict[str, dict]]:
    result = {}
    for kind, items in resources.items():
        result[kind] = {
            r[_KEYS[kind]]: {name: r[name] for name in _COMPARED[kind]} | {
                "_label": describe(kind, r), "_digests": r.get("digests", []),
                "_other_run": is_other_run(kind, r, run_id)}
            for r in items if not is_owned(kind, r, run_id)
        }
    return result


@dataclass
class SnapshotDifference:
    changed: list[str]  # something that existed before was removed or changed
    added: list[str]  # something new that is not a pinned base image
    pulled: list[str]  # pinned base images pulled during the run, kept like the build cache
    other_runs: list[str] = field(default_factory=list)  # another verification run's resources, created or removed


def compare_snapshots(before: dict, after: dict, pinned_digests: set[str]) -> SnapshotDifference:
    changed, added, pulled, other_runs = [], [], [], []
    for kind, items in before.items():
        for key, value in items.items():
            now = after.get(kind, {}).get(key)
            if value.get("_other_run") or (now or {}).get("_other_run"):
                if now != value:
                    other_runs.append(f"{'removed' if now is None else 'changed'}: {value['_label']}")
            elif now is None:
                changed.append(f"removed: {value['_label']}")
            elif {f: now[f] for f in _COMPARED[kind]} != {f: value[f] for f in _COMPARED[kind]}:
                differing = [f for f in _COMPARED[kind] if now[f] != value[f]]
                changed.append(f"changed ({', '.join(differing)}): {value['_label']}")
    for kind, items in after.items():
        for key, value in items.items():
            if key in before.get(kind, {}):
                continue
            digests = {d.split("@", 1)[-1] for d in value.get("_digests", [])}
            if value.get("_other_run"):
                other_runs.append(f"added: {value['_label']}")
            elif kind == "images" and digests & pinned_digests:
                pulled.append(value["_label"])
            else:
                added.append(value["_label"])
    return SnapshotDifference(changed, added, pulled, other_runs)


# --------------------------------------------------------------------------------------------------------------------
# The Compose project.


class Stack:
    """The run's Compose project: both Compose files, the run's env file and its labelling override, with the app
    profile, Keycloak and Redis included since M1-4."""

    def __init__(self, docker: Docker, repo_root: Path, run_id: str, env_file: Path, override_file: Path):
        self.docker = docker
        self.run_id = run_id
        self.project = project_name(run_id)
        deploy = repo_root / "deploy"
        self._files = [deploy / "docker-compose.yml", deploy / "docker-compose.dev.yml", override_file]
        self._env_file = env_file

    @property
    def override_file(self) -> Path:
        return self._files[-1]

    def compose(self, *args: str, check: bool = True, timeout_seconds: float = 600, with_override: bool = True,
                extra_env_file: Optional[Path] = None):
        """extra_env_file: values that take the place of the run's own, such as short session timeouts (M1-3)."""
        base = ["compose", "-p", self.project, "--env-file", str(self._env_file)]
        if extra_env_file is not None:
            base += ["--env-file", str(extra_env_file)]
        for file in self._files if with_override else self._files[:-1]:
            base += ["-f", str(file)]
        return self.docker.run([*base, *self.profiles(), *args], check=check, timeout_seconds=timeout_seconds)

    def compose_command(self) -> list[str]:
        """The whole Compose command of the project, for a script that runs Compose itself: no secret in it."""
        command = ["docker", "compose", "-p", self.project, "--env-file", str(self._env_file)]
        for file in self._files:
            command += ["-f", str(file)]
        return command + self.profiles()

    @staticmethod
    def profiles() -> list[str]:
        return ["--profile", "app"]

    def services(self, with_override: bool = True, all_profiles: bool = False) -> list[str]:
        """Service names only; never the resolved configuration, which holds the secrets. With all_profiles, the
        observability (M1-10) and discovery (M1-11) profiles' services too."""
        extra = ["--profile", "observability", "--profile", "discovery"] if all_profiles else []
        return self.compose(*extra, "config", "--services", with_override=with_override).stdout.split()

    def container(self, service: str) -> str:
        return f"{self.project}-{service}-1"

    def inspect(self, service: str) -> dict:
        return self.docker.json("container", "inspect", self.container(service))[0]

    def state(self, service: str) -> dict:
        return self.inspect(service)["State"]

    def health(self, service: str) -> str:
        state = self.docker.run(
            ["container", "inspect", "--format", "{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}",
             self.container(service)],
            check=False,
        )
        return state.stdout.strip() if state.returncode == 0 else "missing"

    def psql(self, database: str, sql: str) -> str:
        """A query as the superuser inside the PostgreSQL container, which trusts local connections: no password."""
        return self.docker.text(
            "exec", self.container("postgres"), "psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
            "-d", database, "-tAc", sql,
        )

    def rabbitmqctl(self, *args: str):
        """rabbitmqctl inside the broker's container, as its own user: no credentials."""
        return json.loads(self.docker.text("exec", self.container("rabbitmq"), "rabbitmqctl", "--quiet", *args,
                                           "--formatter", "json"))

    def logs(self, service: str) -> tuple[str, str]:
        """Raises DockerError when the log cannot be read: a check never sees an unread log as an empty one."""
        result = self.docker.run(["logs", self.container(service)])
        return result.stdout, result.stderr


# --------------------------------------------------------------------------------------------------------------------
# Cleanup: only resources labelled with this run, and only while holding the run's lock.


@dataclass
class CleanupResult:
    removed: list[str]
    failures: list[str]


class RunLockNotHeld(Exception):
    pass


def unlabelled(owned: dict[str, list[dict]], run_id: str) -> dict[str, list[dict]]:
    """Of the resources found by the run's name or Compose project, those without the run's label."""
    return {kind: [r for r in items if (r["labels"] or {}).get(LABEL) != run_id] for kind, items in owned.items()}


def cleanup(docker: Docker, lock: RunLock, stack: Optional[Stack] = None) -> CleanupResult:
    """'compose down' stops the containers gracefully, but acts on everything in the Compose project, so it runs only
    when everything there carries the run's label. Then each labelled resource is removed by ID; anything found by the
    run's name or project without its label is reported, never removed."""
    if not lock.held:
        raise RunLockNotHeld(f"cleanup of run {lock.run_id} needs its lock")
    run_id = lock.run_id
    removed, failures = [], []
    if stack is not None:
        before = unlabelled(owned_resources(list_resources(docker), run_id), run_id)
        foreign = [describe(kind, r) for kind in ("containers", "volumes", "networks") for r in before[kind]]
        if foreign:
            failures.append(f"compose down skipped, the project holds resources without the run label: "
                            f"{', '.join(foreign)}")
        else:
            result = stack.compose("down", "-v", "--remove-orphans", "--timeout", str(STOP_TIMEOUT_SECONDS),
                                   check=False, timeout_seconds=STOP_TIMEOUT_SECONDS * 4)
            if result.returncode != 0:
                failures.append(docker.describe_failure(["compose", "down"], result))
    owned = owned_resources(list_resources(docker), run_id)
    unlabelled_now = unlabelled(owned, run_id)
    for kind, items in unlabelled_now.items():
        failures += [f"not removed, no run label: {describe(kind, r)}" for r in items]
    labelled = {kind: [r for r in items if r not in unlabelled_now[kind]] for kind, items in owned.items()}
    for container in labelled["containers"]:
        _remove(docker, ["rm", "-f", "-v", container["id"]], describe("containers", container), removed, failures)
    for volume in labelled["volumes"]:
        _remove(docker, ["volume", "rm", volume["name"]], describe("volumes", volume), removed, failures)
    for network in labelled["networks"]:
        _remove(docker, ["network", "rm", network["id"]], describe("networks", network), removed, failures)
    for image in labelled["images"]:
        if not image["tags"]:
            # An untagged image with this run's label: nothing else can refer to it by name.
            _remove(docker, ["image", "rm", image["id"]], describe("images", image), removed, failures)
        for tag in image["tags"]:
            # Only the run's own tags. Another tag on the same image keeps it, and stays.
            if tag.endswith(f":verify-{run_id}"):
                _remove(docker, ["image", "rm", tag], f"image tag {tag}", removed, failures)
    return CleanupResult(removed, failures)


def remove_local_state(run_lock: RunLock, directories: Optional[list[Path]] = None) -> list[str]:
    if not run_lock.held:
        raise RunLockNotHeld(f"removing run {run_lock.run_id}'s files needs its lock")
    run_id = run_lock.run_id
    removed = []
    for directory in directories if directories is not None else state_directories(run_id):
        shutil.rmtree(directory, ignore_errors=True)
        removed.append(f"directory {directory.name}")
    for lock in locks_of_run(run_id):
        lock.unlink(missing_ok=True)
        removed.append(f"lock {lock.name}")
    return removed


def _remove(docker: Docker, args: list[str], label: str, removed: list[str], failures: list[str]) -> None:
    result = docker.run(args, check=False)
    if result.returncode == 0:
        removed.append(label)
    else:
        failures.append(docker.describe_failure(args, result))
