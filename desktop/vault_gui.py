"""Desktop interface for VB PC Vault. Launch with python vault_gui.py."""

import ipaddress
import queue
import re
import secrets
import socket
import threading
import time
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog, ttk

from pcvault_crypto import fingerprint, read_metadata, restore_key_file, restore_words
from pcvault_jobs import Busy, ChangedSource, CutJobs
from pcvault_playback import Playback
from pcvault_storage import VaultStore, make_server
from vb_vault import export_phone_copy, extract_mp4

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


def parse_time(text):
    """Accept elapsed seconds or a clock time with up to three fractional digits."""
    fields = text.strip().split(":")
    if len(fields) > 3 or not re.fullmatch(r"[0-9]{1,12}(?:\.[0-9]{1,3})?", fields[-1]):
        raise ValueError("Enter seconds, minutes:seconds, or hours:minutes:seconds, with up to three decimal places.")
    if any(not re.fullmatch(r"[0-9]{1,12}", part) for part in fields[:-1]):
        raise ValueError("Each part of a clock time must be numeric.")
    whole, _, fraction = fields[-1].partition(".")
    parts = [int(field) for field in fields[:-1]] + [int(whole)]
    if any(part >= 60 for part in parts[1:]):
        raise ValueError("Seconds and minutes after a colon must be below 60.")
    seconds = 0
    for part in parts:
        seconds = seconds * 60 + part
    return seconds * 1000 + int(fraction.ljust(3, "0"))


def clock_time(ms):
    seconds, fraction = divmod(ms, 1000)
    minutes, seconds = divmod(seconds, 60)
    hours, minutes = divmod(minutes, 60)
    clock = f"{hours}:{minutes:02}:{seconds:02}" if hours else f"{minutes}:{seconds:02}"
    return f"{clock}.{fraction:03}"


def cut_range(start_text, end_text):
    start, end = parse_time(start_text), parse_time(end_text)
    if start >= end:
        raise ValueError("The end time must be after the start.")
    if end > (1 << 53):
        raise ValueError("The end time is too large.")
    return start, end


def cut_duration(start_text, end_text):
    if not start_text.strip() or not end_text.strip():
        return "Enter both times to see the duration."
    try:
        start, end = cut_range(start_text, end_text)
    except ValueError as error:
        return str(error)
    return clock_time(end - start)


def saved_clip_choices(metadata):
    clips = metadata.get("clips")
    if not isinstance(clips, list):
        return []
    duration = metadata.get("durationMs")
    choices = []
    for index, clip in enumerate(clips, 1):
        if not isinstance(clip, dict) or clip.get("on", True) is False:
            continue
        start, end = clip.get("start"), clip.get("end")
        if type(start) is not int or type(end) is not int or not 0 <= start < end <= (1 << 53):
            continue
        if type(duration) is int and duration > 0 and end > duration:
            continue
        title = clip.get("name")
        name = "".join(c if c.isprintable() else " " for c in title[:120]).strip() if isinstance(title, str) else ""
        name = name or f"Clip {index}"
        label = f"{name}  ({clock_time(start)} to {clock_time(end)})"
        choices.append((label, start, end))
    return choices


def filter_catalog(rows, query, kind):
    terms = query.casefold().split()
    return [row for row in rows if (kind == "All types" or kind == row[0])
            and all(term in (row[1] + " " + row[2]).casefold() for term in terms)]


class CutDialog(simpledialog.Dialog):
    def __init__(self, parent, source_title, choices=(), phone_height=720):
        self.source_title = source_title
        self.choices = choices
        self.applying_clip = False
        self.phone_height = tk.IntVar(parent, value=phone_height)
        super().__init__(parent, title="Make a vault cut")

    def body(self, frame):
        frame.configure(padx=10, pady=6)
        ttk.Label(frame, text=self.source_title, wraplength=420).grid(row=0, column=0, columnspan=2, sticky="w", pady=4)
        if self.choices:
            ttk.Label(frame, text="Saved phone clip").grid(row=1, column=0, sticky="w")
            self.clip_box = ttk.Combobox(frame, state="readonly", width=38,
                                         values=[label for label, _, _ in self.choices])
            self.clip_box.grid(row=1, column=1, sticky="ew", padx=8, pady=3)
            self.clip_box.bind("<<ComboboxSelected>>", self.use_clip)
        ttk.Label(frame, text="Start").grid(row=2, column=0, sticky="w")
        ttk.Label(frame, text="End").grid(row=3, column=0, sticky="w")
        self.start_text = tk.StringVar(self, value="0")
        self.end_text = tk.StringVar(self)
        self.start = ttk.Entry(frame, textvariable=self.start_text)
        self.start.grid(row=2, column=1, sticky="ew", padx=8, pady=3)
        self.end = ttk.Entry(frame, textvariable=self.end_text)
        self.end.grid(row=3, column=1, sticky="ew", padx=8, pady=3)
        ttk.Label(frame, text="Cut duration").grid(row=4, column=0, sticky="nw", pady=3)
        self.duration = ttk.Label(frame, wraplength=305)
        self.duration.grid(row=4, column=1, sticky="w", padx=8, pady=3)
        self.traces = [(var, var.trace_add("write", self.update_duration))
                       for var in (self.start_text, self.end_text)]
        self.update_duration()
        ttk.Label(frame, text="Use seconds or a clock time such as 1:03.250.").grid(
            row=5, column=0, columnspan=2, sticky="w", pady=4)
        ttk.Separator(frame).grid(row=6, column=0, columnspan=2, sticky="ew", pady=8)
        ttk.Label(frame, text="Phone copy").grid(row=7, column=0, sticky="w")
        sizes = ttk.Frame(frame)
        sizes.grid(row=7, column=1, sticky="w", padx=8, pady=3)
        for height, label in ((720, "720p (smaller)"), (1080, "1080p (more detail)")):
            ttk.Radiobutton(sizes, text=label, variable=self.phone_height, value=height).pack(side="left", padx=(0, 8))
        ttk.Label(frame, wraplength=420, text="The vault remembers this limit after a successful cut. "
                  "Smaller videos keep their size. Both copies stay encrypted.").grid(
            row=8, column=0, columnspan=2, sticky="w", pady=(4, 0))
        return self.end

    def update_duration(self, *_):
        if self.choices and not self.applying_clip and self.clip_box.current() >= 0:
            self.clip_box.set("")
        self.duration.configure(text=cut_duration(self.start_text.get(), self.end_text.get()))

    def destroy(self):
        for var, name in self.traces:
            var.trace_remove("write", name)
        super().destroy()

    def use_clip(self, _event):
        index = self.clip_box.current()
        if index >= 0:
            _, start, end = self.choices[index]
            self.applying_clip = True
            try:
                self.start_text.set(clock_time(start))
                self.end_text.set(clock_time(end))
            finally:
                self.applying_clip = False

    def validate(self):
        try:
            start, end = cut_range(self.start.get(), self.end.get())
        except ValueError as error:
            messagebox.showerror("Cut range", str(error), parent=self)
            return False
        self.result = start, end, self.phone_height.get()
        return True


class VaultWindow:
    def __init__(self, root):
        self.root = root
        root.title("VB PC Vault")
        root.geometry("880x590")
        root.minsize(720, 530)
        self.store = self.jobs = self.server = self.playback = None
        self.names = {}
        self.catalog_rows = []
        self.visible_rows = []
        self.busy = self.closing = self.in_action = False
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
        library.rowconfigure(1, weight=1)
        library.columnconfigure(0, weight=1)
        filters = ttk.Frame(library)
        filters.grid(row=0, column=0, columnspan=2, sticky="ew", pady=(0, 6))
        ttk.Label(filters, text="Find by name or ID").pack(side="left")
        self.query = tk.StringVar()
        self.search_box = ttk.Entry(filters, textvariable=self.query, width=26)
        self.search_box.pack(side="left", fill="x", expand=True, padx=6)
        self.kind = tk.StringVar(value="All types")
        self.kind_box = ttk.Combobox(filters, textvariable=self.kind, width=12, state="readonly",
                                     values=("All types", "Vault video", "PC source", "PC master"))
        self.kind_box.pack(side="left")
        self.count = tk.StringVar()
        ttk.Label(filters, textvariable=self.count).pack(side="left", padx=6)
        self.view = ttk.Treeview(library, columns=("kind", "id"), selectmode="browse")
        for column, label, size in (("#0", "Video", 255), ("kind", "Type", 110), ("id", "Source / master ID", 265)):
            self.view.heading(column, text=label, anchor="w")
            self.view.column(column, width=size, minwidth=85, stretch=(column != "kind"))
        self.view.grid(row=1, column=0, sticky="nsew")
        bar = ttk.Scrollbar(library, command=self.view.yview)
        self.view.configure(yscrollcommand=bar.set)
        bar.grid(row=1, column=1, sticky="ns")
        self.view.bind("<<TreeviewSelect>>", lambda event: self.controls())
        tools = ttk.Frame(library)
        tools.grid(row=2, column=0, columnspan=2, sticky="ew", pady=(8, 0))
        self.register = self.button(tools, "Add PC video…", lambda: self.add_video(False))
        self.ingest = self.button(tools, "Import .vbv…", lambda: self.add_video(True))
        self.copy = self.button(tools, "Copy ID", self.copy_id)
        self.reload = self.button(tools, "Refresh", self.refresh)
        cut_tools = ttk.Frame(library)
        cut_tools.grid(row=3, column=0, columnspan=2, sticky="ew", pady=(6, 0))
        self.cut = self.button(cut_tools, "Make a cut…", self.make_cut)
        self.phone_copy = self.button(cut_tools, "Save encrypted phone copy…", self.save_phone_copy)
        self.play = self.button(cut_tools, "Play on this PC", self.toggle_playback)
        self.export = self.button(cut_tools, "Save video copy…", self.export_video_copy)
        self.query.trace_add("write", lambda *_: self.show_rows())
        self.kind.trace_add("write", lambda *_: self.show_rows())
        ttk.Label(area, textvariable=self.status, wraplength=770).grid(row=3, column=0, sticky="ew", pady=(8, 0))
        root.protocol("WM_DELETE_WINDOW", self.close_window)
        self.controls()
        root.after(125, self.poll)

    def button(self, parent, text, command):
        def invoke():
            # Native dialogs run a nested event loop. A catalog refresh during
            # a picker would occupy the worker just as the selection is submitted.
            self.in_action = True
            try:
                command()
            finally:
                self.in_action = False
        b = ttk.Button(parent, text=text, command=invoke)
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
            self.copy: unlocked and bool(ident), self.cut: unlocked and bool(ident),
            self.play: unlocked and (self.playback is not None or kind in ("Vault video", "PC master")),
            self.export: unlocked and kind in ("Vault video", "PC master"), self.phone_copy: unlocked and kind == "PC master",
            self.reload: unlocked, self.search_box: unlocked, self.kind_box: unlocked,
        }
        for widget, allowed in enabled.items():
            widget.state(["!disabled" if allowed and not self.busy and not self.closing else "disabled"])
        self.host.configure(state="normal" if unlocked and not self.server and not self.busy and not self.closing else "disabled")
        self.listen.configure(text="Stop receiver" if self.server else "Start Wi-Fi receiver")
        self.play.configure(text="Stop playback" if self.playback is not None else "Play on this PC")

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
        if self.playback is not None and self.playback.process.poll() is not None:
            code = self.playback.process.returncode
            self.stop_playback()
            self.status.set("Playback finished." if code == 0 else "Playback exited. Try saving a copy and using another player.")
            self.controls()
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
        elif self.server and not self.busy and not self.in_action and time.monotonic() >= self.next_refresh:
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
            self.catalog_rows = rows
            for _, title, ident in rows:
                if title not in ("Unavailable encrypted video", "Unavailable registered video"):
                    self.names[ident] = title
            if focus:
                self.query.set("")
                self.kind.set("All types")
            self.show_rows(focus)
        self.task(None, lambda: catalog(store, jobs, names), show)

    def show_rows(self, focus=None):
        rows = filter_catalog(self.catalog_rows, self.query.get(), self.kind.get())
        self.count.set(f"{len(rows)} of {len(self.catalog_rows)}" if self.store else "")
        if rows != self.visible_rows:
            previous = self.view.selection()
            self.visible_rows = rows
            items = self.view.get_children()
            if items:
                self.view.delete(*items)
            for kind, title, ident in rows:
                row = kind + ":" + ident
                self.view.insert("", "end", iid=row, text=title, values=(kind, ident))
                if row in previous:
                    self.view.selection_set(row)
        if focus:
            for kind, _, ident in rows:
                if ident == focus:
                    row = kind + ":" + ident
                    self.view.selection_set(row)
                    self.view.see(row)
                    break
        self.controls()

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

    def make_cut(self):
        kind, ident = self.selected()
        if not ident or not self.store:
            return
        if kind == "PC source":
            self.choose_cut(ident, [])
            return
        store = self.store
        def read_clips():
            with store.path_for(ident).open("rb") as source:
                return saved_clip_choices(read_metadata(store.key, source))
        def opened(choices):
            if not self.closing and self.store is store:
                self.status.set("Choose the range to cut.")
                self.choose_cut(ident, choices)
        self.task("Reading saved clip times…", read_clips, opened)

    def choose_cut(self, ident, choices):
        store, jobs = self.store, self.jobs
        dialog = CutDialog(self.root, self.names.get(ident, "Selected video"), choices, jobs.desktop_phone_height())
        if dialog.result is None:
            return
        start, end, height = dialog.result
        job_id = secrets.token_hex(16)
        def render():
            try:
                result = jobs.run(store, ident, job_id, start, end, android_height=height)
            except Busy:
                raise ValueError("The PC is rendering another cut. Try again when it finishes.") from None
            except ChangedSource:
                raise ValueError("The PC source has changed. Add the current file and select it again.") from None
            master_id = (result.parent / "master-id").read_text(encoding="ascii").strip()
            try:
                jobs.remember_desktop_phone_height(height)
            except OSError:
                return master_id, False
            return master_id, True
        def finished(result):
            master_id, remembered = result
            message = "Cut saved. Select Save encrypted phone copy to transfer it to Android."
            if not remembered:
                message += " The phone size preference could not be saved."
            self.status.set(message)
            self.refresh(focus=master_id)
        self.task(f"Rendering the PC master and phone copy (up to {height}p)…", render, finished)

    def save_phone_copy(self):
        kind, ident = self.selected()
        if kind != "PC master" or not self.jobs:
            return
        dest = filedialog.asksaveasfilename(parent=self.root, title="Save encrypted phone copy",
                                            initialfile=f"{ident}-phone.vbv", defaultextension=".vbv",
                                            filetypes=[("VB encrypted video", "*.vbv")])
        if dest:
            jobs = self.jobs
            self.task("Copying and verifying encrypted video…", lambda: export_phone_copy(jobs, ident, Path(dest)),
                      lambda _: self.status.set("Phone copy saved. In VB Player, open PC vault, then Edit a video on the PC to import the .vbv."))

    def stop_playback(self):
        if self.playback is not None:
            self.playback.close()
            self.playback = None

    def toggle_playback(self):
        if self.playback is not None:
            self.stop_playback()
            self.status.set("Playback stopped.")
            self.controls()
            return
        kind, ident = self.selected()
        if kind not in ("Vault video", "PC master") or not self.store:
            return
        store = self.store

        def started(playback):
            if self.closing or self.store is not store:
                playback.close()
                return
            self.playback = playback
            self.status.set("Playing on this PC. The stored video remains encrypted.")

        self.task("Starting private playback…", lambda: Playback(store, ident), started)

    def export_video_copy(self):
        kind, ident = self.selected()
        if kind not in ("PC master", "Vault video") or not self.store:
            return
        suffix = ".mp4" if kind == "PC master" else ""
        if kind == "Vault video":
            try:
                with self.store.path_for(ident).open("rb") as source:
                    label = read_metadata(self.store.key, source).get("name")
                ext = Path(label).suffix.lower() if isinstance(label, str) else ""
                if ext in (".mp4", ".mov", ".m4v", ".mkv", ".webm", ".avi", ".wmv", ".mts", ".3gp"):
                    suffix = ext
            except (OSError, ValueError, KeyError):
                pass
        dest = filedialog.asksaveasfilename(parent=self.root, title="Save an unencrypted video copy",
                                            initialfile=ident + suffix, defaultextension=suffix,
                                            filetypes=[("All files", "*")])
        if not dest:
            return
        if not messagebox.askokcancel("Save unencrypted copy", "This copy will be readable outside the vault. Save it?", parent=self.root):
            return
        store = self.store
        self.task("Verifying and exporting video…", lambda: extract_mp4(store, ident, Path(dest)),
                  lambda _: self.status.set("Saved the verified video copy."))

    def close_vault(self):
        self.stop_playback()
        if self.server:
            self.stop_receiver(then=self.close_vault)
            return
        self.store = self.jobs = None
        self.names.clear()
        self.catalog_rows = []
        self.query.set("")
        self.kind.set("All types")
        self.show_rows()
        self.key_label.set("Locked")
        self.address.set("")
        self.status.set("Vault locked.")
        self.controls()

    def close_window(self):
        self.stop_playback()
        self.closing = True
        self.controls()


if __name__ == "__main__":
    window = tk.Tk()
    VaultWindow(window)
    window.mainloop()
