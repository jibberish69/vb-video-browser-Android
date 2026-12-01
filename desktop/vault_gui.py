"""Desktop interface for VB PC Vault. Launch with python vault_gui.py."""

import ipaddress
import queue
import re
import socket
import threading
import time
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog, ttk

from pcvault_crypto import fingerprint, read_metadata, restore_key_file, restore_words
from pcvault_jobs import CutJobs
from pcvault_storage import VaultStore, make_server
from vb_vault import extract_mp4

ID = re.compile(r"[0-9a-f]{32}")


def local_addresses():
    try:
        entries = socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_STREAM)
    except OSError:
        entries = []
    addresses = {entry[4][0] for entry in entries}
    return sorted(addresses - {"127.0.0.1", "0.0.0.0"}) + ["127.0.0.1"]


def catalog(store, jobs, names):
    masters = set()
    for record in jobs.results.glob("*/master-id"):
        try:
            masters.add(record.read_text(encoding="ascii").strip())
        except FileNotFoundError:
            continue
    rows = []
    for asset_id in store.ids():
        title = names.get(asset_id)
        if title is None:
            try:
                with store.path_for(asset_id).open("rb") as source:
                    meta = read_metadata(store.key, source)
                title = str(meta.get("name") or "Untitled video")
            except (OSError, ValueError, KeyError):
                title = "Unavailable encrypted video"
        kind = "PC master" if asset_id in masters else "Vault video"
        rows.append((kind, title, asset_id))
    for record in jobs.sources.iterdir():
        if ID.fullmatch(record.name):
            title = names.get(record.name)
            if title is None:
                try:
                    title = jobs.source_name(record.name)
                except (OSError, ValueError):
                    title = "Unavailable registered video"
            rows.append(("PC source", title, record.name))
    return sorted(rows, key=lambda r: (r[0] != "PC master", r[1].casefold(), r[2]))


class VaultWindow:
    def __init__(self, root):
        self.root = root
        root.title("VB PC Vault")
        root.geometry("850x535")
        root.minsize(700, 475)
        self.store = self.jobs = self.server = None
        self.names = {}
        self.visible_rows = []
        self.busy = self.closing = False
        self.inbox = queue.SimpleQueue()
        self.next_refresh = 0
        self.folder = tk.StringVar(value=str(Path.home() / "VB-PC-Vault"))
        self.key_label = tk.StringVar(value="Locked")
        self.address = tk.StringVar()
        self.listener = tk.StringVar(value="Receiver off")
        self.status = tk.StringVar(value="Open your phone’s vault using a key backup or recovery words.")
        area = ttk.Frame(root, padding=14)
        area.pack(fill="both", expand=True)
        area.columnconfigure(0, weight=1)
        area.rowconfigure(2, weight=1)

        access = ttk.LabelFrame(area, text="Vault", padding=9)
        access.grid(row=0, column=0, sticky="ew")
        access.columnconfigure(0, weight=1)
        ttk.Entry(access, textvariable=self.folder, state="readonly").grid(row=0, column=0, sticky="ew")
        self.choose = ttk.Button(access, text="Choose folder…", command=self.choose_folder)
        self.choose.grid(row=0, column=1, padx=(8, 0))
        actions = ttk.Frame(access)
        actions.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(8, 0))
        self.file_key = self.button(actions, "Open key backup…", lambda: self.unlock(True))
        self.word_key = self.button(actions, "Enter recovery words…", lambda: self.unlock(False))
        self.lock = self.button(actions, "Lock", self.close_vault)
        ttk.Label(actions, textvariable=self.key_label).pack(side="right")

        network = ttk.LabelFrame(area, text="Phone connection", padding=9)
        network.grid(row=1, column=0, sticky="ew", pady=8)
        ttk.Label(network, text="PC address").pack(side="left", padx=(0, 6))
        self.host = ttk.Combobox(network, width=18, textvariable=self.address)
        self.host.pack(side="left", padx=(0, 8))
        self.listen = self.button(network, "Start Wi-Fi receiver", self.toggle_receiver)
        ttk.Label(network, textvariable=self.listener).pack(side="left", padx=4)

        library = ttk.LabelFrame(area, text="Videos and finished cuts", padding=9)
        library.grid(row=2, column=0, sticky="nsew")
        library.rowconfigure(0, weight=1)
        library.columnconfigure(0, weight=1)
        self.view = ttk.Treeview(library, columns=("kind", "id"), selectmode="browse")
        for column, label, size in (("#0", "Video", 255), ("kind", "Type", 110), ("id", "Source / master ID", 265)):
            self.view.heading(column, text=label, anchor="w")
            self.view.column(column, width=size, minwidth=85, stretch=(column != "kind"))
        self.view.grid(row=0, column=0, sticky="nsew")
        bar = ttk.Scrollbar(library, command=self.view.yview)
        self.view.configure(yscrollcommand=bar.set)
        bar.grid(row=0, column=1, sticky="ns")
        self.view.bind("<<TreeviewSelect>>", lambda event: self.controls())
        tools = ttk.Frame(library)
        tools.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(8, 0))
        self.register = self.button(tools, "Add PC video…", lambda: self.add_video(False))
        self.ingest = self.button(tools, "Import .vbv…", lambda: self.add_video(True))
        self.copy = self.button(tools, "Copy ID", self.copy_id)
        self.export = self.button(tools, "Save master as MP4…", self.export_master)
        self.reload = self.button(tools, "Refresh", self.refresh)
        ttk.Label(area, textvariable=self.status, wraplength=770).grid(row=3, column=0, sticky="ew", pady=(8, 0))
        root.protocol("WM_DELETE_WINDOW", self.close_window)
        self.controls()
        root.after(125, self.poll)

    @staticmethod
    def button(parent, text, command):
        b = ttk.Button(parent, text=text, command=command)
        b.pack(side="left", padx=(0, 6))
        return b

    def selected(self):
        ids = self.view.selection()
        return ids[0].split(":", 1) if ids else ("", "")

    def controls(self):
        unlocked = self.store is not None
        kind, ident = self.selected()
        enabled = {
            self.choose: not unlocked, self.file_key: not unlocked, self.word_key: not unlocked,
            self.lock: unlocked, self.listen: unlocked, self.register: unlocked, self.ingest: unlocked,
            self.copy: unlocked and bool(ident), self.export: unlocked and kind == "PC master", self.reload: unlocked,
        }
        for widget, allowed in enabled.items():
            widget.state(["!disabled" if allowed and not self.busy and not self.closing else "disabled"])
        self.host.configure(state="normal" if unlocked and not self.server and not self.busy and not self.closing else "disabled")
        self.listen.configure(text="Stop receiver" if self.server else "Start Wi-Fi receiver")

    def task(self, message, action, done):
        if self.busy:
            return
        self.busy = True
        self.controls()
        if message:
            self.status.set(message)
        def work():
            try:
                self.inbox.put((done, action(), None))
            except Exception as error:
                self.inbox.put((done, None, error))
        threading.Thread(target=work, name="vault-desktop", daemon=False).start()

    def poll(self):
        if self.busy:
            try:
                done, result, error = self.inbox.get_nowait()
            except queue.Empty:
                pass
            else:
                self.busy = False
                if error:
                    self.status.set(str(error) or "Operation failed.")
                    if not self.closing:
                        messagebox.showerror("VB PC Vault", str(error) or "Operation failed.", parent=self.root)
                else:
                    done(result)
                self.controls()
        if self.closing and not self.busy:
            if not self.server:
                self.root.destroy()
                return
            self.stop_receiver()
        elif self.server and not self.busy and time.monotonic() >= self.next_refresh:
            self.refresh()
        self.root.after(125, self.poll)

    def choose_folder(self):
        chosen = filedialog.askdirectory(parent=self.root, title="Choose a private PC vault folder")
        if chosen:
            self.folder.set(chosen)

    def unlock(self, use_file):
        if use_file:
            path = filedialog.askopenfilename(parent=self.root, title="Open the phone’s key backup", filetypes=[("VB key backup", "*.vbkey"), ("All files", "*")])
            if not path:
                return
            secret = simpledialog.askstring("Key backup", "Backup passphrase", show="*", parent=self.root)
        else:
            secret = simpledialog.askstring("Recover vault key", "Enter all 34 words in order, separated by spaces.", show="*", parent=self.root)
        if not secret:
            return
        folder = Path(self.folder.get())
        def open_vault():
            key = restore_key_file(path, secret) if use_file else restore_words(secret)
            return VaultStore(folder, key), CutJobs(folder / "edits", key), local_addresses()
        def opened(result):
            self.store, self.jobs, addresses = result
            self.key_label.set("Key " + fingerprint(self.store.key))
            self.host.configure(values=addresses)
            self.address.set(addresses[0])
            self.status.set("Vault open. Choose the PC’s Wi-Fi address to receive from the phone.")
            self.refresh()
        self.task("Opening vault…", open_vault, opened)

    def refresh(self, focus=None):
        if not self.store:
            return
        self.next_refresh = time.monotonic() + 8
        store, jobs, names = self.store, self.jobs, self.names.copy()
        def show(rows):
            previous = self.view.selection()
            if rows == self.visible_rows:
                if focus:
                    for kind, _, asset_id in rows:
                        if asset_id == focus:
                            row = kind + ":" + asset_id
                            self.view.selection_set(row)
                            self.view.see(row)
                            break
                return
            self.visible_rows = rows
            items = self.view.get_children()
            if items:
                self.view.delete(*items)
            for kind, title, ident in rows:
                row = kind + ":" + ident
                self.view.insert("", "end", iid=row, text=title, values=(kind, ident))
                if title != "Unavailable encrypted video":
                    self.names[ident] = title
                if ident == focus or row in previous:
                    self.view.selection_set(row)
                    if focus:
                        self.view.see(row)
        self.task(None, lambda: catalog(store, jobs, names), show)

    def add_video(self, encrypted):
        types = [("VB encrypted video", "*.vbv")] if encrypted else [("Videos", "*.mp4 *.mov *.mkv *.webm *.avi *.m4v *.wmv *.mts"), ("All files", "*")]
        source = filedialog.askopenfilename(parent=self.root, filetypes=types)
        if not source:
            return
        def added(ident):
            if not encrypted:
                self.names[ident] = Path(source).name
            self.status.set("Video ready. Select Copy ID to use it for a cut on the phone.")
            self.refresh(focus=ident)
        function = self.store.import_file if encrypted else self.jobs.register
        self.task("Verifying encrypted video…" if encrypted else "Identifying the PC video…", lambda: function(Path(source)), added)

    def copy_id(self):
        kind, ident = self.selected()
        if ident:
            self.root.clipboard_clear()
            self.root.clipboard_append(ident)
            self.status.set("Copied " + kind.lower() + " ID.")

    def toggle_receiver(self):
        if self.server:
            self.stop_receiver()
            return
        try:
            host = ipaddress.IPv4Address(self.address.get().strip())
            if host.is_unspecified or host.is_multicast:
                raise ValueError
        except ValueError:
            messagebox.showerror("PC address", "Enter the IPv4 address of a network interface on this PC.", parent=self.root)
            return
        store, jobs = self.store, self.jobs
        def start():
            srv = make_server(store, str(host), 8788, socket.gethostname(), cut_handler=jobs.handle)
            # Stop and lock must wait for in-flight transfers and render jobs.
            srv.daemon_threads = False
            threading.Thread(target=srv.serve_forever, name="vault-receiver", daemon=True).start()
            return srv
        def started(server):
            self.server = server
            self.listener.set(f"http://{host}:{server.server_port}")
            self.status.set("Enter the displayed address in VB Player on the same trusted network."
                            if not host.is_loopback else "Listening on this PC only. Select the Wi-Fi address for a phone.")
        self.task("Starting receiver…", start, started)

    def stop_receiver(self, then=None):
        server = self.server
        def stop():
            server.shutdown()
            server.server_close()
        def stopped(_):
            self.server = None
            self.listener.set("Receiver off")
            self.status.set("Receiver stopped.")
            if then:
                then()
        self.task("Stopping receiver after active transfers and cuts finish…", stop, stopped)

    def export_master(self):
        kind, ident = self.selected()
        if kind != "PC master":
            return
        dest = filedialog.asksaveasfilename(parent=self.root, title="Save an unencrypted copy of the PC master",
                                            defaultextension=".mp4", filetypes=[("MP4 video", "*.mp4")])
        if not dest:
            return
        if not messagebox.askokcancel("Save unencrypted copy", "This MP4 will be readable outside the vault. Save the copy?", parent=self.root):
            return
        store = self.store
        self.task("Verifying and exporting master…", lambda: extract_mp4(store, ident, Path(dest)),
                  lambda _: self.status.set("Exported the verified MP4."))

    def close_vault(self):
        if self.server:
            self.stop_receiver(then=self.close_vault)
            return
        self.store = self.jobs = None
        self.names.clear()
        self.visible_rows = []
        items = self.view.get_children()
        if items:
            self.view.delete(*items)
        self.key_label.set("Locked")
        self.address.set("")
        self.status.set("Vault locked.")
        self.controls()

    def close_window(self):
        self.closing = True
        self.controls()


if __name__ == "__main__":
    window = tk.Tk()
    VaultWindow(window)
    window.mainloop()
