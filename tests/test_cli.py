import json

from codewalk.cli import main

from conftest import EXAMPLES


def test_run_save_and_replay(tmp_path, capsys, monkeypatch):
    monkeypatch.chdir(EXAMPLES)
    saved = tmp_path / "walk.json"
    code = main(["run", "shop.checkout:checkout", "--input", "cart_vip.json", "--narrator", "rules", "--save", str(saved)])
    out = capsys.readouterr().out
    assert code == 0
    assert "Intercepted shop.payments.charge" in out and "Done" in out

    data = json.loads(saved.read_text())
    assert data["steps"][-1]["kind"] == "done"
    assert main(["replay", str(saved)]) == 0
    assert "apply_discount" in capsys.readouterr().out


def test_run_reports_bad_target(capsys, monkeypatch):
    monkeypatch.chdir(EXAMPLES)
    assert main(["run", "shop.checkout:nope", "--narrator", "rules"]) == 2
    assert "no function 'nope'" in capsys.readouterr().err
