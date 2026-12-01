"""A local desktop companion for VB Player. Run with --help for examples of supported commands."""
import argparse
import getpass
import os
from pathlib import Path
import socket
import ssl
import tempfile

from pcvault_crypto import fingerprint, open_container, restore_key_file, restore_words
from pcvault_jobs import CutJobs
from pcvault_render import render_cut
from pcvault_storage import VaultStore, make_server


def extract_mp4(store, asset_id, destination):
    """Explicitly publish a verified plaintext file to a new user-chosen path."""
    destination = Path(destination)
    if destination.exists():
        raise FileExistsError("Choose a new output filename")
    source = store.path_for(asset_id)
    fd, staging = tempfile.mkstemp(dir=destination.parent, prefix=".vb-export-")
    try:
        with os.fdopen(fd, "wb") as output, source.open("rb") as encrypted:
            open_container(store.key, encrypted, output)
            output.flush()
            os.fsync(output.fileno())
        if os.name == "nt":
            os.rename(staging, destination)  # Windows refuses to replace an existing path.
        else:
            os.link(staging, destination)
    finally:
        Path(staging).unlink(missing_ok=True)


def parser():
    command = argparse.ArgumentParser(description=__doc__)
    command.add_argument("--root", type=Path, default=Path.home() / "VB-PC-Vault", help="private vault folder")
    command.add_argument("--backup", type=Path, help="passphrase-protected .vbkey (otherwise enter 34 recovery words)")
    commands = command.add_subparsers(dest="action", required=True)
    serve = commands.add_parser("serve", help="receive uploads and exact-cut jobs")
    serve.add_argument("--listen", default="127.0.0.1", help="PC interface address to bind for Wi-Fi access")
    serve.add_argument("--port", type=int, default=8788)
    serve.add_argument("--name", default=socket.gethostname())
    serve.add_argument("--cert", type=Path, help="optional trusted TLS certificate chain")
    serve.add_argument("--tls-key", type=Path, help="TLS private key for that chain")
    register = commands.add_parser("register", help="make an existing PC video available for phone-directed cuts")
    register.add_argument("source", type=Path)
    item = commands.add_parser("import", help="verify Android .vbv folder exports")
    item.add_argument("files", nargs="+", type=Path)
    commands.add_parser("list", help="list verified vault asset IDs")
    commands.add_parser("jobs", help="list completed job IDs and PC master asset IDs")
    info = commands.add_parser("info", help="verify an asset and show its encrypted name and duration")
    info.add_argument("id")
    show = commands.add_parser("export", help="save an ordinary plaintext copy of a vault asset")
    show.add_argument("id")
    show.add_argument("destination", type=Path)
    cut = commands.add_parser("cut", help="cut a local source or vault asset on the PC")
    which = cut.add_mutually_exclusive_group(required=True)
    which.add_argument("--source", type=Path)
    which.add_argument("--id")
    cut.add_argument("--start-ms", type=int, required=True)
    cut.add_argument("--end-ms", type=int, required=True)
    cut.add_argument("--master", type=Path, required=True)
    cut.add_argument("--android-copy", type=Path)
    cut.add_argument("--allow-plaintext", action="store_true", help="permit a plaintext MP4 from a private source")
    return command


def main(argv=None):
    args = parser().parse_args(argv)
    if args.action == "serve" and bool(args.cert) != bool(args.tls_key):
        raise ValueError("Set both TLS options together.")
    key = (restore_key_file(args.backup, getpass.getpass("Backup passphrase: "))
           if args.backup else restore_words(getpass.getpass("34 recovery words: ")))
    store = VaultStore(args.root, key)
    jobs = CutJobs(store.root / "edits", key)
    if args.action == "serve":
        with make_server(store, args.listen, args.port, args.name, cut_handler=jobs.handle) as server:
            scheme = "http"
            if args.cert:
                tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                tls.load_cert_chain(args.cert, args.tls_key)
                server.socket = tls.wrap_socket(server.socket, server_side=True)
                scheme = "https"
            host, port = server.server_address[:2]
            print(f"Vault {fingerprint(key)} listening at {scheme}://{host}:{port}. Ctrl+C stops it.", flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
    elif args.action == "register":
        print(jobs.register(args.source))
    elif args.action == "import":
        for source in args.files:
            print(store.import_file(source))
    elif args.action == "list":
        for asset in store.ids():
            print(asset)
    elif args.action == "jobs":
        for master in sorted(jobs.results.glob("*/master-id")):
            print(f"{master.parent.name}  {master.read_text(encoding='ascii')}")
    elif args.action == "info":
        with store.path_for(args.id).open("rb") as source:
            _, metadata = open_container(key, source)
        print(f"{metadata.get('name', '')} ({metadata.get('durationMs', '?')} ms)")
    elif args.action == "export":
        extract_mp4(store, args.id, args.destination)
    elif args.action == "cut":
        source = args.source if args.source is not None else store.path_for(args.id)
        render_cut(source, args.start_ms, args.end_ms, args.master, android_copy=args.android_copy,
                   key=key, allow_plaintext=args.allow_plaintext)


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError, RuntimeError) as error:
        raise SystemExit(f"Vault: {error}") from None
