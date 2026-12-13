"""Exercise the Native command entry and its actual process exit codes."""
from pathlib import Path
import subprocess
import sys
import tempfile


def smoke(binary, cwd):
    def run(*args, code=0):
        result = subprocess.run([binary, *args], cwd=cwd, timeout=10, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        assert result.returncode == code, (args, result.returncode, result.stdout)
        return result.stdout

    assert "demo:greet" in run()
    assert "demo:greet" in run("list")
    assert "Neton " in run("--version")
    assert "--loud" in run("help", "demo:greet")
    assert "Who to greet" in run("demo:greet", "--help")
    assert "Hello, Ada" in run("demo:greet", "Ada")
    assert run("demo:greet", "--times", "2", "-3", "--server.port=12345", "--loud").count("HELLO, -3") == 2
    assert "Hello, --env=prod" in run("demo:greet", "--", "--env=prod")
    run("demo:greet", "Ada", "--times=-1", code=3)
    assert "Hello, Ada" in run("--env=test", "demo:greet", "Ada")
    run("serve", code=2)
    run("demo:greet", code=2)
    run("missing", code=2)
    for value in ("--times=private-value", "--unknown=private-value", "--missing.key=private-value"):
        assert "private-value" not in run("demo:greet", "Ada", value, code=2)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        smoke(Path(sys.argv[1]).resolve(), tmp)
    print("Command smoke passed")
