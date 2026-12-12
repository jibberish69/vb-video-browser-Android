"""Shared child process defaults for local media tools."""
import os
from pathlib import Path
import shutil
import subprocess


TOOLS = ("ffmpeg", "ffprobe", "ffplay")
_override = None


def selected_folder():
    return _override


def _program(folder, name):
    return folder / (name + ".exe" if os.name == "nt" else name)


def _executable(path):
    return path.is_file() and os.access(path, os.X_OK)


def find_suite(folder):
    """Inspect only the selected directory and its bin directory, without running programs."""
    root = Path(folder).absolute()
    for candidate in (root, root / "bin"):
        if all(_executable(_program(candidate, name)) for name in TOOLS):
            return candidate
    raise ValueError("Choose a folder containing all three programs, or its parent.")


def select_folder(folder):
    # The desktop only changes this while idle. Never store an executable
    # location from an external folder in the vault or the system PATH.
    global _override
    _override = None if folder is None else find_suite(folder)


def lookup(name, folder):
    if name not in TOOLS:
        raise ValueError("Unknown video tool.")
    if folder is None:
        found = shutil.which(name)
        return os.path.abspath(found) if found else None
    path = _program(folder, name)
    return str(path) if _executable(path) else None


def tool_path(name):
    return lookup(name, _override)


def require_tool(name):
    path = tool_path(name)
    if not path:
        raise FileNotFoundError(name + " is missing. Open Video tools to select a full FFmpeg build.")
    return path


def process_options(stdin=subprocess.DEVNULL):
    # Keep the ephemeral URL local, even when a proxy or FFmpeg report log is configured.
    env = {k: v for k, v in os.environ.items() if k.lower() not in
           ("ffreport", "http_proxy", "https_proxy", "all_proxy", "no_proxy")}
    env["no_proxy"] = "127.0.0.1"
    return dict(stdin=stdin, stderr=subprocess.DEVNULL, env=env,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
