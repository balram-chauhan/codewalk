import json
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
EXAMPLES = ROOT / "examples"


@pytest.fixture
def vip_input():
    return json.loads((EXAMPLES / "cart_vip.json").read_text())


@pytest.fixture
def tmp_project(tmp_path, monkeypatch):
    """A tiny project with a boundary we can record for real."""
    (tmp_path / "svc.py").write_text(
        "def fetch(x):\n"
        "    return {'v': x * 2}\n"
        "\n"
        "\n"
        "class Calc:\n"
        "    def run(self, x):\n"
        "        '''Docstrings are skipped when placing the first stop.'''\n"
        "        r = fetch(x)\n"
        "        return r['v'] + 1\n"
        "\n"
        "\n"
        "def main(x):\n"
        "    r = fetch(x)\n"
        "    return r['v'] + 1\n"
    )
    return tmp_path
