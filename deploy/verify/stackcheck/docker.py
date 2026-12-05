"""The only way the stack verification runs Docker: argument lists, no shell, no secret in any argument."""

import json
import os
import re
import subprocess
from dataclasses import dataclass
from typing import Callable, Optional, Sequence

DEFAULT_TIMEOUT_SECONDS = 300

# What a failed command's report keeps of its output: the last lines, and before them the first earlier lines that name
# a failure. A build's cause, such as a Maven or Maven Wrapper error, comes long before its last lines, which only
# repeat the exit code. Both counts are bounded, and a long line keeps its start and its end.
TAIL_LINES = 15
CAUSE_LINES = 10
LINE_LENGTH = 400
_NAMES_A_FAILURE = re.compile(r"error|fail|fatal|not found|cannot|could not|denied|exit code", re.IGNORECASE)

# Variables that would change what Compose reads or resolves. The run passes everything through its own env file, so
# none of these may leak in from the caller's environment.
_STRIPPED_PREFIXES = ("HOOKFERRY_", "POSTGRES_", "RABBITMQ_", "COMPOSE_")
_STRIPPED_SUFFIXES = ("_DB_PASSWORD",)


class SecretInArgument(Exception):
    """A command was about to receive a secret or marker as an argument; it was not run."""


class DockerError(Exception):
    """A Docker command failed. The message holds its redacted output."""


@dataclass(frozen=True)
class Completed:
    returncode: int
    stdout: str
    stderr: str


def clean_environment(base: Optional[dict] = None) -> dict:
    environment = dict(os.environ if base is None else base)
    for name in list(environment):
        if name.startswith(_STRIPPED_PREFIXES) or name.endswith(_STRIPPED_SUFFIXES):
            del environment[name]
    return environment


class Docker:
    """Runs docker commands. contains_secret guards every argument; redact cleans the text of an error."""

    def __init__(self, contains_secret: Callable[[str], bool], redact: Callable[[str], str]):
        self._contains_secret = contains_secret
        self._redact = redact
        self._endpoint: dict[str, str] = {}

    def pin_endpoint(self, variables: dict[str, str]) -> None:
        """Every later command, Compose's included, uses this endpoint: DOCKER_HOST or DOCKER_CONTEXT, checked to be
        local by preflight. A 'docker context use' elsewhere during the run cannot move it."""
        self._endpoint = dict(variables)

    def _environment(self) -> dict:
        environment = clean_environment()
        if self._endpoint:
            environment.pop("DOCKER_HOST", None)
            environment.pop("DOCKER_CONTEXT", None)
            environment.update(self._endpoint)
        return environment

    def run(
        self,
        args: Sequence[str],
        check: bool = True,
        input_bytes: Optional[bytes] = None,
        pass_values: Optional[dict[str, str]] = None,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
    ) -> Completed:
        """Runs 'docker <args>'.

        pass_values are set in the docker CLI's own environment only, for '-e NAME' to forward them into a container:
        the value never appears in an argument.
        """
        for arg in args:
            if self._contains_secret(arg):
                raise SecretInArgument(f"refused to run docker {args[0]}: an argument holds a generated value")
        environment = self._environment()
        environment.update(pass_values or {})
        try:
            completed = subprocess.run(
                ["docker", *args],
                input=input_bytes,
                capture_output=True,
                env=environment,
                timeout=timeout_seconds,
            )
        except subprocess.TimeoutExpired as error:
            raise DockerError(f"docker {args[0]} did not finish within {timeout_seconds:g} s") from error
        result = Completed(
            completed.returncode,
            completed.stdout.decode("utf-8", "replace"),
            completed.stderr.decode("utf-8", "replace"),
        )
        if check and result.returncode != 0:
            raise DockerError(self.describe_failure(args, result))
        return result

    def script(self, script: str, args: Sequence[str], timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS) -> Completed:
        """Runs a POSIX shell script of the repository that runs docker itself, with the same guard on its arguments
        and the same environment as run(): the pinned endpoint and nothing that changes what Compose resolves. Its
        output is returned unredacted, for the caller to read what it printed, and never put in an error message."""
        for arg in args:
            if self._contains_secret(arg):
                raise SecretInArgument(f"refused to run {script}: an argument holds a generated value")
        try:
            completed = subprocess.run(["sh", script, *args], capture_output=True, env=self._environment(),
                                       timeout=timeout_seconds)
        except subprocess.TimeoutExpired as error:
            raise DockerError(f"{script} did not finish within {timeout_seconds:g} s") from error
        return Completed(completed.returncode, completed.stdout.decode("utf-8", "replace"),
                         completed.stderr.decode("utf-8", "replace"))

    def text(self, *args: str, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS) -> str:
        return self.run(args, timeout_seconds=timeout_seconds).stdout.strip()

    def json(self, *args: str):
        return json.loads(self.run(args).stdout)

    def describe_failure(self, args: Sequence[str], result: Completed) -> str:
        # Redacted before lines are cut, so a cut never leaves part of a secret that the redactor no longer recognises.
        kept = failure_lines(self._redact(result.stderr.strip() or result.stdout.strip()))
        return self._redact(f"docker {' '.join(args[:3])} ... exited {result.returncode}: " + " | ".join(kept))


def failure_lines(output: str) -> list[str]:
    """The lines a failure report keeps: up to CAUSE_LINES earlier lines that name a failure, each once, then "...",
    then the last TAIL_LINES lines. Blank lines are left out."""
    lines = [line.strip() for line in output.splitlines() if line.strip()]
    tail = lines[-TAIL_LINES:]
    causes: list[str] = []
    for line in lines[:-TAIL_LINES]:
        if _NAMES_A_FAILURE.search(line) and line not in causes and line not in tail:
            causes.append(line)
            if len(causes) == CAUSE_LINES:
                break
    return [_shorten(line) for line in (causes + ["..."] if causes else []) + tail]


def _shorten(line: str) -> str:
    if len(line) <= LINE_LENGTH:
        return line
    half = (LINE_LENGTH - 5) // 2
    return f"{line[:half]} ... {line[-half:]}"
