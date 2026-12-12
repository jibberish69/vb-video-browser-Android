"""Start the source edition. Only install dependencies in a dedicated local environment."""
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
RUNTIME = HERE / ".vb-runtime"
REQUIREMENT = "cryptography>=44,<51"
TK_HELP = "Modify your Python installation to include Tcl/Tk and IDLE, then reopen VB PC Vault."


def crypto_ready():
    try:
        from cryptography import __version__
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        return 44 <= int(__version__.split(".")[0]) < 51 and callable(AESGCM)
    except (ImportError, OSError, ValueError):
        return False


def install_and_restart():
    if "--after-install" in sys.argv:
        print("Could not load cryptography. Use a fresh extraction and a supported Python build.")
        return 1
    print("VB PC Vault needs", REQUIREMENT)
    print("Setup will download the dependency and its libraries into .vb-runtime beside the app.")
    try:
        consent = input("Install now? [y/N] ").strip().lower()
    except EOFError:
        consent = ""
    if consent not in ("yes", "y"):
        print("Setup cancelled. You can also use the manual installation steps in README.md.")
        return 1
    python = RUNTIME / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    try:
        if not RUNTIME.exists():
            subprocess.run([sys.executable, "-I", "-m", "venv", str(RUNTIME)], check=True)
        if not (RUNTIME / "pyvenv.cfg").is_file() or not python.is_file():
            print("The local runtime is incomplete. Extract a fresh copy to a new folder and try again.")
            return 1
        subprocess.run([str(python), "-I", "-m", "pip", "--isolated", "--require-virtualenv",
                        "--disable-pip-version-check", "install", "--only-binary=:all:", REQUIREMENT],
                       check=True)
        return subprocess.run([str(python), "-I", str(HERE / "vault_start.py"), "--after-install"]).returncode
    except (OSError, subprocess.CalledProcessError):
        print("Setup failed. Check your connection, Python's pip installation and folder write access.")
        return 1


def configure_media():
    local = HERE / "ffmpeg" / "bin"
    if local.is_dir():
        os.environ["PATH"] = os.pathsep.join([str(local), os.environ.get("PATH") or os.defpath])
    missing = [name for name in ("ffmpeg", "ffprobe", "ffplay") if not shutil.which(name)]
    if missing:
        print("Missing video tools:", ", ".join(missing))
        print("For editing and playback, put the full FFmpeg build in ffmpeg/bin beside the app")
        print("or on PATH and restart. Vault transfers can still run.")


def main():
    if sys.version_info < (3, 12):
        print("Install Python 3.12 or newer with Tcl/Tk and pip.")
        return 1
    try:
        import tkinter as tk
        from tkinter import ttk
    except (ImportError, OSError):
        print(TK_HELP)
        return 1
    if not crypto_ready():
        return install_and_restart()
    configure_media()
    sys.path.insert(0, str(HERE))  # The Windows launcher uses isolated Python.
    try:
        runpy.run_path(str(HERE / "vault_gui.py"), run_name="__main__")
    except tk.TclError:
        print("Could not open the desktop window. Start it in a graphical session.", TK_HELP)
        return 1
    except (ImportError, FileNotFoundError):
        print("Missing application files. Extract the complete ZIP into a fresh folder.")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
