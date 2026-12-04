"""Bounded waiting: the only module of the stack verification allowed to sleep.

Every asynchronous assertion waits with a monotonic deadline and fails with the last value it observed, so a timeout
says what was seen instead of hanging or passing by luck.
"""

import time
from typing import Callable, TypeVar

T = TypeVar("T")

DEFAULT_INTERVAL_SECONDS = 0.5


class WaitTimeout(Exception):
    """A condition was not met before its deadline."""

    def __init__(self, description: str, timeout_seconds: float, last_value: object):
        self.description = description
        self.timeout_seconds = timeout_seconds
        self.last_value = last_value
        super().__init__(f"timed out after {timeout_seconds:g} s waiting for {description}; last seen: {last_value!r}")


class ConditionBroken(Exception):
    """A state that had to hold for a whole window changed during it."""

    def __init__(self, description: str, after_seconds: float, value: object):
        self.description = description
        self.after_seconds = after_seconds
        self.value = value
        super().__init__(f"{description} stopped holding after {after_seconds:.1f} s; seen: {value!r}")


def _identity(value):
    return bool(value)


def wait_until(
    description: str,
    probe: Callable[[], T],
    timeout_seconds: float,
    until: Callable[[T], bool] = _identity,
    interval_seconds: float = DEFAULT_INTERVAL_SECONDS,
) -> T:
    """Calls probe until until(value) is true and returns that value, or raises WaitTimeout at the deadline.

    The probe runs at least once, and once more at the deadline, so a slow probe cannot skip the last observation.
    """
    deadline = time.monotonic() + timeout_seconds
    while True:
        value = probe()
        if until(value):
            return value
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise WaitTimeout(description, timeout_seconds, value)
        time.sleep(min(interval_seconds, remaining))


def holds_for(
    description: str,
    probe: Callable[[], T],
    duration_seconds: float,
    condition: Callable[[T], bool] = _identity,
    interval_seconds: float = DEFAULT_INTERVAL_SECONDS,
) -> int:
    """Asserts that condition(probe()) is true at every observation for the whole window; returns the count.

    Raises ConditionBroken at the first observation that is false.
    """
    start = time.monotonic()
    deadline = start + duration_seconds
    observations = 0
    while True:
        value = probe()
        observations += 1
        if not condition(value):
            raise ConditionBroken(description, time.monotonic() - start, value)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return observations
        time.sleep(min(interval_seconds, remaining))
