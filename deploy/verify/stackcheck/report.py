"""Check results: one line per check, every line redacted before it is printed or written."""

import json
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Callable, Optional, TextIO

PASS, FAIL, SKIP, MANUAL = "PASS", "FAIL", "SKIP", "MANUAL"


@dataclass(frozen=True)
class Result:
    status: str
    check_id: str
    name: str
    detail: str


class Report:
    """Collects results and prints them as they happen.

    MANUAL marks what the script cannot check by itself (rendering in a browser): it is listed, never counted as passed.
    """

    def __init__(self, redact: Callable[[str], str] = lambda text: text, out: TextIO = sys.stdout):
        self._redact = redact
        self._out = out
        self.results: list[Result] = []
        self.lines: list[str] = []

    def check(self, check_id: str, name: str, ok: bool, detail: object = "") -> bool:
        self._record(PASS if ok else FAIL, check_id, name, detail)
        return bool(ok)

    def fail(self, check_id: str, name: str, detail: object = "") -> None:
        self._record(FAIL, check_id, name, detail)

    def skip(self, check_id: str, name: str, reason: str) -> None:
        self._record(SKIP, check_id, name, reason)

    def manual(self, check_id: str, name: str, note: str) -> None:
        self._record(MANUAL, check_id, name, note)

    def info(self, text: str) -> None:
        self._emit(text)

    def section(self, title: str) -> None:
        self._emit(f"== {title}")

    @property
    def failed(self) -> list[Result]:
        return [result for result in self.results if result.status == FAIL]

    def summary(self) -> str:
        counts = {status: sum(1 for r in self.results if r.status == status) for status in (PASS, FAIL, SKIP, MANUAL)}
        line = (
            f"== {len(self.results)} checks: {counts[PASS]} passed, {counts[FAIL]} failed, "
            f"{counts[SKIP]} skipped, {counts[MANUAL]} manual"
        )
        self._emit(line)
        for result in self.failed:
            self._emit(f"   failed: {result.check_id} {result.name}")
        return line

    def write_evidence(self, directory: Path, metadata: Optional[dict] = None) -> list[Path]:
        """Writes the printed lines and the results, both already redacted."""
        directory.mkdir(parents=True, exist_ok=True)
        lines_file = directory / "results.txt"
        json_file = directory / "results.json"
        lines_file.write_text("\n".join(self.lines) + "\n", encoding="utf-8")
        document = {"metadata": metadata or {}, "results": [asdict(result) for result in self.results]}
        json_file.write_text(self._redact(json.dumps(document, indent=2)) + "\n", encoding="utf-8")
        return [lines_file, json_file]

    def _record(self, status: str, check_id: str, name: str, detail: object) -> None:
        detail_text = self._redact(str(detail)) if detail not in (None, "", [], {}) else ""
        result = Result(status, check_id, self._redact(name), detail_text)
        self.results.append(result)
        self._emit(f"{status} {check_id} {result.name}" + (f": {detail_text}" if detail_text else ""), redacted=True)

    def _emit(self, text: str, redacted: bool = False) -> None:
        line = text if redacted else self._redact(text)
        self.lines.append(line)
        print(line, file=self._out, flush=True)
