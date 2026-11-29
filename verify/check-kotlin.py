"""Run the project's Kotlin tests with its pinned SDK and compiler."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory

from kotlin_build import ROOT, prepare

with TemporaryDirectory(prefix="cloudstream-verify-") as path:
    tools = Path(os.environ.get("CLOUDEXTENSIONS_TOOLS", ROOT / ".tools")).resolve()
    prepare(tools, Path(path))
