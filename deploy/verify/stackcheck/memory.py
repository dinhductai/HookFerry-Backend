"""M1-12: what the containers use, recorded beside the check results as an observation, never judged."""

import re

from .context import Context

UNITS = {"B": 1 / 2**20, "KiB": 1 / 1024, "MiB": 1.0, "GiB": 1024.0}
USED = re.compile(r"^([0-9.]+)([KMG]?i?B)")


def mebibytes(usage: str) -> float:
    """The used part of docker stats' "215.3MiB / 512MiB"."""
    amount, unit = USED.match(usage).groups()
    return float(amount) * UNITS[unit]


def observe(ctx: Context, when: str) -> None:
    names = ctx.docker.text("ps", "--format", "{{.Names}}", "--filter",
                            f"label=com.docker.compose.project={ctx.stack.project}").split()
    rows = ctx.docker.text("stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}}", *names)
    used = {}
    for row in rows.splitlines():
        name, usage = row.split(" ", 1)
        used[name.removeprefix(f"{ctx.stack.project}-")] = mebibytes(usage)
    each = ", ".join(f"{name} {amount:.0f}" for name, amount in sorted(used.items(), key=lambda item: -item[1]))
    ctx.report.info(f"OBSERVE memory {when}: {sum(used.values()):.0f} MiB in {len(used)} containers ({each})")
