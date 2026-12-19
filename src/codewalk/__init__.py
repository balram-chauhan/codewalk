"""Codewalk: walk through your code like a debugger, narrated by AI."""

__version__ = "0.1.0"

from .model import Boundary, Step, WalkConfig  # noqa: E402

__all__ = ["Boundary", "Step", "WalkConfig", "__version__"]
