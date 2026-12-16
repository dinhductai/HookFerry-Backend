"""Image pin rules: every base image is a tag plus its digest, and the Testcontainers images match Compose's.

Dependabot updates the Compose files and Dockerfiles; it does not read the Java tests. This check makes such a pull
request fail until TestDatabase and TestBroker carry the same digest.
"""

import re
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

PINNED = re.compile(r"^(?P<name>[a-z0-9][a-z0-9._/-]*):(?P<tag>[A-Za-z0-9._-]+)@(?P<digest>sha256:[0-9a-f]{64})$")
COMPOSE_IMAGE = re.compile(r"^\s*image:\s*(?P<ref>[^\s#]+)", re.MULTILINE)  # a trailing comment is allowed
DOCKERFILE_FROM = re.compile(r"^FROM\s+(?:--platform=\S+\s+)?(?P<ref>\S+)", re.MULTILINE | re.IGNORECASE)
TESTCONTAINERS_PARSE = re.compile(r'DockerImageName\.parse\(\s*"(?P<ref>[^"]*)"\s*\)')
TESTCONTAINERS_PINNED = re.compile(r"^(?P<name>[a-z0-9][a-z0-9._/-]*)@(?P<digest>sha256:[0-9a-f]{64})$")
# An image named by a string where a container is created: new GenericContainer<>("…"), new RabbitMQContainer("…"),
# .withImage("…") or DockerImageName.of("…"). Such a name escapes the digest rule, so it is refused.
TESTCONTAINERS_STRING = re.compile(
    r'(?:new\s+\w*Container\s*(?:<[^>]*>)?\s*\(\s*"|\.withImage(?:Name)?\(\s*"|DockerImageName\.of\(\s*")'
    r'(?P<ref>[^"]*)"')
TEST_SOURCES = "*/src/test/java/**/*.java"
FULL_SHA = re.compile(r"^[0-9a-f]{40}$")

COMPOSE_FILES = ("deploy/docker-compose.yml", "deploy/docker-compose.dev.yml")
SERVICE_DOCKERFILES = (
    "management-service/Dockerfile",
    "ingestion-service/Dockerfile",
    "delivery-service/Dockerfile",
    "bff-service/Dockerfile",
)
# Keycloak's image (M1-2): its build and run stages use the same base image.
KEYCLOAK_DOCKERFILE = "deploy/keycloak/Dockerfile"
FRONTEND_DOCKERFILES = ("apps/shell/Dockerfile", "apps/operations/Dockerfile", "apps/management/Dockerfile")


@dataclass(frozen=True)
class Pin:
    file: str
    name: str
    tag: str
    digest: str


@dataclass(frozen=True)
class Problem:
    file: str
    message: str


def compose_references(text: str) -> list[str]:
    """Image references written in a Compose file; '${…}' references are the services' own images."""
    return [m.group("ref").strip("\"'") for m in COMPOSE_IMAGE.finditer(text) if not m.group("ref").startswith("${")]


def dockerfile_references(text: str) -> list[str]:
    stages = {m.group(1).lower() for m in re.finditer(r"^FROM\s+\S+\s+AS\s+(\S+)", text, re.MULTILINE | re.IGNORECASE)}
    return [m.group("ref") for m in DOCKERFILE_FROM.finditer(text) if m.group("ref").lower() not in stages]


def parse_pins(file: str, references: list[str], problems: list[Problem]) -> list[Pin]:
    pins = []
    for reference in references:
        match = PINNED.match(reference)
        if match:
            pins.append(Pin(file, match.group("name"), match.group("tag"), match.group("digest")))
        else:
            problems.append(Problem(file, f"{reference} is not pinned as name:tag@sha256:<digest>"))
    return pins


def testcontainers_pins(root: Path, problems: list[Problem]) -> list[Pin]:
    """Every image the Java tests name, in any test source of any module. Each must be name@sha256:<digest>, given
    to DockerImageName.parse; an image without a digest, or named by a plain string, is a problem."""
    pins = []
    for path in sorted(root.glob(TEST_SOURCES)):
        file = path.relative_to(root).as_posix()
        text = path.read_text(encoding="utf-8")
        for match in TESTCONTAINERS_PARSE.finditer(text):
            pinned = TESTCONTAINERS_PINNED.match(match.group("ref"))
            if pinned:
                pins.append(Pin(file, pinned.group("name"), "", pinned.group("digest")))
            else:
                problems.append(Problem(file, f'DockerImageName.parse("{match.group("ref")}") has no '
                                              "name@sha256:<digest>"))
        for match in TESTCONTAINERS_STRING.finditer(text):
            problems.append(Problem(file, f'the image "{match.group("ref")}" is named by a string; use a '
                                          "DockerImageName.parse constant pinned by digest"))
    return pins


def check_pins(root: Path, frontend: Optional[Path] = None) -> tuple[list[Pin], list[Problem]]:
    """All pins of the backend checkout (and of a frontend checkout when given), and every rule they break."""
    problems: list[Problem] = []
    compose: list[Pin] = []
    for file in COMPOSE_FILES:
        compose += parse_pins(file, compose_references((root / file).read_text(encoding="utf-8")), problems)
    dockerfile_pins: list[Pin] = []
    for file in SERVICE_DOCKERFILES:
        dockerfile_pins += parse_pins(file, dockerfile_references((root / file).read_text(encoding="utf-8")), problems)
    keycloak_pins = parse_pins(KEYCLOAK_DOCKERFILE,
                               dockerfile_references((root / KEYCLOAK_DOCKERFILE).read_text(encoding="utf-8")), problems)
    if len({f"{pin.tag}@{pin.digest}" for pin in keycloak_pins}) > 1:
        problems.append(Problem(KEYCLOAK_DOCKERFILE, "the build and run stages use different Keycloak images"))
    frontend_pins: list[Pin] = []
    if frontend is not None:
        for file in FRONTEND_DOCKERFILES:
            text = (frontend / file).read_text(encoding="utf-8")
            frontend_pins += parse_pins(f"frontend:{file}", dockerfile_references(text), problems)

    # The service images build from the same JDK and run on the same JRE.
    by_name: dict[tuple[str, str], set[str]] = {}
    for pin in dockerfile_pins:
        by_name.setdefault((pin.name, pin.tag.split("-", 1)[-1]), set()).add(f"{pin.tag}@{pin.digest}")
    for (name, kind), values in sorted(by_name.items()):
        if len(values) > 1:
            problems.append(Problem("*-service/Dockerfile", f"{name} ({kind}) differs between the services: {sorted(values)}"))

    # Testcontainers uses the Compose images, pinned by the same digest.
    compose_digests = {pin.name: pin.digest for pin in compose}
    test_pins = testcontainers_pins(root, problems)
    if not test_pins:
        problems.append(Problem("*-service/src/test", "no Testcontainers image pin found"))
    for pin in test_pins:
        expected = compose_digests.get(pin.name)
        if expected is None:
            problems.append(Problem(pin.file, f"{pin.name} is not an image of the Compose files"))
        elif pin.digest != expected:
            problems.append(Problem(pin.file, f"{pin.name}@{pin.digest[:19]}... differs from Compose's {expected[:19]}..."))

    return compose + dockerfile_pins + keycloak_pins + frontend_pins + test_pins, problems


def frontend_revision_problem(root: Path) -> Optional[str]:
    path = root / "deploy" / "verify" / "frontend-revision"
    if not path.is_file():
        return "deploy/verify/frontend-revision is missing"
    value = path.read_text(encoding="utf-8").strip()
    return None if FULL_SHA.match(value) else "deploy/verify/frontend-revision is not a full 40-character commit SHA"


def read_frontend_revision(root: Path) -> str:
    return (root / "deploy" / "verify" / "frontend-revision").read_text(encoding="utf-8").strip()
