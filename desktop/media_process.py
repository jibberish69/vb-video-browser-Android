"""Shared child process defaults for local media tools."""
import os
import subprocess


def process_options(stdin=subprocess.DEVNULL):
    # Keep the ephemeral URL local, even when a proxy or FFmpeg report log is configured.
    env = {k: v for k, v in os.environ.items() if k.lower() not in
           ("ffreport", "http_proxy", "https_proxy", "all_proxy", "no_proxy")}
    env["no_proxy"] = "127.0.0.1"
    return dict(stdin=stdin, stderr=subprocess.DEVNULL, env=env,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
