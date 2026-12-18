"""Values generated for one run, the env file that carries them, and the redaction and scanning that keep them out of
every output.

The values are throwaway: they exist only while the run's disposable project exists. They are still treated as secrets,
so the checks prove that the stack keeps real ones out of its logs and its images.
"""

import json
import secrets
import string
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import quote

# Characters a password must survive: shell, env-file and JSON metacharacters, a space and a backtick (as S2 checked).
# Never "'" or a newline, because the env file single-quotes each value, and never "{", so no value holds "${", which
# Spring would resolve as a placeholder.
PASSWORD_SPECIALS = '$"\\#;&|<> `'
PASSWORD_LENGTH = 40
TOKEN_LENGTH = 48  # the seed token must have 43 to 64 URL-safe characters
FORBIDDEN_IN_VALUES = ("'", "\n", "\r", "${")

SECRET_NAMES = (
    "POSTGRES_PASSWORD",
    "MANAGEMENT_DB_PASSWORD",
    "INGESTION_DB_PASSWORD",
    "DELIVERY_DB_PASSWORD",
    "RABBITMQ_DEFAULT_PASS",
    "MANAGEMENT_RABBITMQ_PASSWORD",
    "INGESTION_RABBITMQ_PASSWORD",
    "DELIVERY_RABBITMQ_PASSWORD",
    "HOOKFERRY_DEV_SEED_TOKEN",
    "KEYCLOAK_DB_PASSWORD",
    "REDIS_PASSWORD",
    "HOOKFERRY_BFF_CLIENT_SECRET",
    "HOOKFERRY_INGESTION_CLIENT_SECRET",
    "HOOKFERRY_DELIVERY_CLIENT_SECRET",
    "HOOKFERRY_INSTALLATION_KEY",
)
# 32 random bytes as 64 hexadecimal characters, the only format the services take (M1-8).
HEX_KEY_NAMES = ("HOOKFERRY_INSTALLATION_KEY",)
# Values that Redis's configuration, install.sh and the services take as letters, digits, "-" and "_" only (M1-3,
# M1-4): generated as tokens.
URL_SAFE_NAMES = ("REDIS_PASSWORD", "HOOKFERRY_BFF_CLIENT_SECRET", "HOOKFERRY_INGESTION_CLIENT_SECRET",
                  "HOOKFERRY_DELIVERY_CLIENT_SECRET",
                  # RabbitMQ's definitions are JSON, where '"' and '\' would end or escape the value (TD-50).
                  "RABBITMQ_DEFAULT_PASS", "MANAGEMENT_RABBITMQ_PASSWORD", "INGESTION_RABBITMQ_PASSWORD",
                  "DELIVERY_RABBITMQ_PASSWORD")


def generate_password(rng: secrets.SystemRandom = secrets.SystemRandom()) -> str:
    """40 characters with every special character at least once, starting and ending with a letter or digit."""
    alphanumeric = string.ascii_letters + string.digits
    alphabet = alphanumeric + PASSWORD_SPECIALS
    middle = list(PASSWORD_SPECIALS) + [rng.choice(alphabet) for _ in range(PASSWORD_LENGTH - 2 - len(PASSWORD_SPECIALS))]
    rng.shuffle(middle)
    return rng.choice(alphanumeric) + "".join(middle) + rng.choice(alphanumeric)


def generate_token() -> str:
    """48 URL-safe characters (36 random bytes)."""
    return secrets.token_urlsafe(TOKEN_LENGTH * 3 // 4)


def generate_secrets() -> dict[str, str]:
    values = {}
    for name in SECRET_NAMES:
        url_safe = name.endswith("_TOKEN") or name in URL_SAFE_NAMES
        if name in HEX_KEY_NAMES:
            values[name] = secrets.token_hex(32)
        else:
            values[name] = generate_token() if url_safe else generate_password()
    return values


def generate_marker(prefix: str) -> str:
    """A synthetic value that must never reach a log: 's14' + prefix + 16 hex characters."""
    return f"s14{prefix}{secrets.token_hex(8)}"


def env_file_text(values: dict[str, str]) -> str:
    """KEY='value' lines. Compose takes a single-quoted value literally: no escapes, no interpolation."""
    lines = []
    for key, value in values.items():
        if any(forbidden in value for forbidden in FORBIDDEN_IN_VALUES):
            raise ValueError(f"the value of {key} cannot be single-quoted safely")
        lines.append(f"{key}='{value}'")
    return "\n".join(lines) + "\n"


def write_env_file(directory: Path, values: dict[str, str]) -> Path:
    """Writes the env file with mode 0600 (on POSIX) before any value is written to it."""
    path = directory / "verify.env"
    path.touch(mode=0o600, exist_ok=False)
    path.write_text(env_file_text(values), encoding="utf-8")
    return path


def variants(value: str) -> set[str]:
    """The forms a value can take in output: as is, escaped inside a JSON string, and percent-encoded."""
    return {value, json.dumps(value)[1:-1], quote(value, safe="")}


@dataclass
class Redactor:
    """Replaces every form of each secret and marker with its name; finds them in text without printing them."""

    secrets: dict[str, str]
    markers: dict[str, str] = field(default_factory=dict)

    def _patterns(self):
        for name, value in list(self.secrets.items()) + list(self.markers.items()):
            for form in variants(value):
                yield name, form

    def redact(self, text: str) -> str:
        # Longest forms first, so a value that contains another is replaced whole.
        for name, form in sorted(self._patterns(), key=lambda pattern: -len(pattern[1])):
            text = text.replace(form, f"<{name}>")
        return text

    def find(self, text: str, names: tuple[str, ...] = ()) -> dict[str, int]:
        """Counts occurrences per name (all names when none are given). Never returns the values."""
        counts: dict[str, int] = {}
        for name, form in self._patterns():
            if names and name not in names:
                continue
            found = text.count(form)
            if found:
                counts[name] = counts.get(name, 0) + found
        return counts

    def contains_any(self, text: str) -> bool:
        return any(form in text for _, form in self._patterns())

    def github_mask_commands(self) -> list[str]:
        """GitHub Actions' documented masking: the runner hides these values in the job log from then on."""
        return [f"::add-mask::{form}" for _, form in self._patterns()]
