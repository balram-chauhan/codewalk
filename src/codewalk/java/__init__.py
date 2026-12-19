"""Java (and Kotlin) support: build settings, the bundled JDI debug adapter and target parsing.

The adapter and the in-JVM runner ship as Java sources inside this package and
are compiled once with the developer's own JDK into a cache folder. Nothing is
downloaded.
"""

from __future__ import annotations

import glob
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

SOURCES = Path(__file__).with_name("src")
BUILD_FILES = ("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")


class JavaSetupError(RuntimeError):
    """The JDK, the classpath or the target is not usable."""


# -- targets ----------------------------------------------------------------


def is_java_project(cwd: str) -> bool:
    return any(os.path.isfile(os.path.join(cwd, name)) for name in BUILD_FILES)


def looks_like_java_target(target: str) -> bool:
    left = re.split(r"[#:]", target)[0]
    return "#" in target or left.endswith((".java", ".kt"))


def normalize_target(target: str, cwd: str) -> str:
    """Return ``pkg.Class#method`` for ``pkg.Class#method``, ``pkg.Class:method``,
    ``pkg.Class.method`` or ``path/to/Class.java:method``."""
    if "#" in target:
        left, _, method = target.rpartition("#")
    elif ":" in target and not re.match(r"^[A-Za-z]:[\\/]", target):
        left, _, method = target.rpartition(":")
    else:
        left, _, method = target.rpartition(".")
    if not left or not method:
        raise JavaSetupError(f"a Java target looks like 'com.example.Checkout#checkout', got '{target}'")
    if left.endswith((".java", ".kt")):
        path = Path(cwd, left)
        if not path.is_file():
            raise JavaSetupError(f"no such file: {path}")
        text = path.read_text(encoding="utf-8", errors="replace")
        pkg = re.search(r"^\s*package\s+([\w.]+)", text, re.MULTILINE)
        cls = path.stem
        if path.suffix == ".kt" and not re.search(rf"\b(class|object|interface)\s+{re.escape(cls)}\b", text):
            cls += "Kt"  # top-level Kotlin functions live in FileNameKt
        left = f"{pkg.group(1)}.{cls}" if pkg else cls
    return f"{left}#{method}"


# -- JDK --------------------------------------------------------------------


def find_java(configured: str | None = None) -> str:
    """The ``java`` that runs the developer's code."""
    if configured:
        return configured
    home = os.environ.get("JAVA_HOME")
    exe = "java.exe" if os.name == "nt" else "java"
    if home and os.path.isfile(os.path.join(home, "bin", exe)):
        return os.path.join(home, "bin", exe)
    found = shutil.which("java")
    if not found:
        raise JavaSetupError("no Java found: install a JDK 11+ and put it on PATH or set JAVA_HOME")
    return found


def find_javac(java: str) -> str:
    exe = "javac.exe" if os.name == "nt" else "javac"
    sibling = os.path.join(os.path.dirname(os.path.realpath(java)), exe)
    if os.path.isfile(sibling):
        return sibling
    for candidate in (os.path.join(os.environ.get("JAVA_HOME", ""), "bin", exe), shutil.which("javac")):
        if candidate and os.path.isfile(candidate):
            return candidate
    raise JavaSetupError("Codewalk needs a JDK (javac), not just a JRE, the first time it runs Java code")


def _cache_root() -> Path:
    if os.environ.get("CODEWALK_CACHE"):
        return Path(os.environ["CODEWALK_CACHE"])
    if sys.platform == "win32":
        return Path(os.environ.get("LOCALAPPDATA", Path.home())) / "codewalk" / "cache"
    return Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "codewalk"


def _sources_hash() -> str:
    digest = hashlib.sha256()
    for path in sorted(SOURCES.rglob("*.java")):
        digest.update(str(path.relative_to(SOURCES)).encode())
        digest.update(path.read_bytes())
    return digest.hexdigest()[:16]


def ensure_compiled(java: str) -> str:
    """Compile the adapter and runner once per Codewalk version. Returns the classes folder."""
    out = _cache_root() / "java" / _sources_hash()
    marker = out / ".complete"
    if marker.is_file():
        return str(out)
    javac = find_javac(java)
    runner = sorted(str(p) for p in (SOURCES / "dev" / "codewalk" / "runner").glob("*.java"))
    adapter = sorted(str(p) for p in (SOURCES / "dev" / "codewalk" / "adapter").glob("*.java"))
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix="build-", dir=out.parent))

    def javac_run(args: list[str]) -> subprocess.CompletedProcess:
        return subprocess.run([javac, "-g", "-nowarn", "-encoding", "UTF-8", *args], capture_output=True, text=True)

    # The runner runs inside the developer's JVM, which may be as old as Java 8.
    for release in (["--release", "8", "-Xlint:-options"], ["--release", "11"], []):
        done = javac_run([*release, "-d", str(tmp), *runner])
        if done.returncode == 0:
            break
    else:
        raise JavaSetupError(f"could not compile the Codewalk Java runner:\n{done.stderr}")
    done = javac_run(["-cp", str(tmp), "-d", str(tmp), *adapter])
    if done.returncode != 0:
        raise JavaSetupError(f"could not compile the Codewalk Java debug adapter (needs JDK 11+):\n{done.stderr}")
    (tmp / ".complete").write_text("ok")
    try:
        tmp.rename(out)
    except OSError:  # another process won the race
        shutil.rmtree(tmp, ignore_errors=True)
    return str(out)


# -- project layout -----------------------------------------------------------


def _existing(paths: list[str]) -> list[str]:
    seen: list[str] = []
    for p in paths:
        p = os.path.abspath(p)
        if os.path.exists(p) and p not in seen:
            seen.append(p)
    return seen


def default_source_paths(cwd: str) -> list[str]:
    patterns = ["src/main/java", "src/main/kotlin", "src/test/java", "src/test/kotlin", "src"]
    found: list[str] = []
    for depth in ("", "*/", "*/*/"):
        for pattern in patterns:
            found += sorted(glob.glob(os.path.join(cwd, depth + pattern)))
    return _existing(found + [cwd])


def default_class_dirs(cwd: str) -> list[str]:
    patterns = [
        "target/classes",
        "target/test-classes",
        "build/classes/java/main",
        "build/classes/kotlin/main",
        "build/resources/main",
        "build/classes/java/test",
        "build/classes/kotlin/test",
        "out/production/*",
    ]
    found: list[str] = []
    for depth in ("", "*/", "*/*/"):
        for pattern in patterns:
            found += sorted(glob.glob(os.path.join(cwd, depth + pattern)))
    return _existing(found)


_GRADLE_INIT = """
allprojects { p ->
    p.plugins.withId('java') {
        p.tasks.register('codewalkClasspath') {
            def cp = p.sourceSets.main.runtimeClasspath
            doLast { println('CODEWALK_CP=' + cp.asPath) }
        }
    }
}
"""


def _newest_build_file(cwd: str) -> float:
    times = [os.path.getmtime(p) for name in BUILD_FILES for p in glob.glob(os.path.join(cwd, "**", name), recursive=True)]
    return max(times, default=0.0)


def dependency_classpath(cwd: str, log=None) -> list[str]:
    """Library jars from Maven or Gradle, cached in .codewalk/classpath.txt until a build file changes."""
    cache = Path(cwd, ".codewalk", "classpath.txt")
    if cache.is_file() and cache.stat().st_mtime >= _newest_build_file(cwd):
        return [p for p in cache.read_text(encoding="utf-8").split(os.pathsep) if p]
    entries: list[str] | None = None
    try:
        if os.path.isfile(os.path.join(cwd, "pom.xml")):
            entries = _maven_classpath(cwd)
        elif any(os.path.isfile(os.path.join(cwd, n)) for n in BUILD_FILES):
            entries = _gradle_classpath(cwd)
    except (OSError, subprocess.SubprocessError) as exc:
        if log:
            log(f"codewalk: could not read dependencies from the build ({exc}); set \"classpath\" in codewalk.json")
    if entries is None:
        return []
    cache.parent.mkdir(exist_ok=True)
    (cache.parent / ".gitignore").write_text("*\n")
    cache.write_text(os.pathsep.join(entries), encoding="utf-8")
    return entries


def _tool(cwd: str, wrapper: str, name: str) -> str | None:
    suffix = {"mvnw": ".cmd", "gradlew": ".bat"}[wrapper] if os.name == "nt" else ""
    wrapped = os.path.join(cwd, wrapper + suffix)
    if os.path.isfile(wrapped):
        return wrapped
    return shutil.which(name)


def _maven_classpath(cwd: str) -> list[str] | None:
    mvn = _tool(cwd, "mvnw", "mvn")
    if not mvn:
        return None
    with tempfile.TemporaryDirectory() as tmp:
        out_file = os.path.join(tmp, "cp.txt")
        done = subprocess.run(
            [mvn, "-q", "-B", "dependency:build-classpath", f"-Dmdep.outputFile={out_file}", "-Dmdep.includeScope=test"],
            cwd=cwd, capture_output=True, text=True, timeout=600,
        )
        if done.returncode != 0 or not os.path.isfile(out_file):
            raise subprocess.SubprocessError((done.stdout + done.stderr)[-500:])
        text = Path(out_file).read_text(encoding="utf-8").strip()
    return [p for p in text.split(os.pathsep) if p]


def _gradle_classpath(cwd: str) -> list[str] | None:
    gradle = _tool(cwd, "gradlew", "gradle")
    if not gradle:
        return None
    with tempfile.TemporaryDirectory() as tmp:
        init = os.path.join(tmp, "codewalk.gradle")
        Path(init).write_text(_GRADLE_INIT, encoding="utf-8")
        done = subprocess.run(
            [gradle, "-q", "--no-configuration-cache", "-I", init, "codewalkClasspath"],
            cwd=cwd, capture_output=True, text=True, timeout=600,
        )
    if done.returncode != 0:
        raise subprocess.SubprocessError((done.stdout + done.stderr)[-500:])
    entries: list[str] = []
    for line in done.stdout.splitlines():
        if line.startswith("CODEWALK_CP="):
            entries += [p for p in line[len("CODEWALK_CP="):].split(os.pathsep) if p and p not in entries]
    return entries
