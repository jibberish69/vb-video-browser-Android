"""Desktop interface for VB PC Vault. Launch with python vault_gui.py."""

import ipaddress
import os
import queue
import re
import secrets
import socket
import sys
import threading
import time
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog, ttk

from clip_time import clock_time, parse_time, saved_clip_choices
from studio_demo import make_demo
from media_process import TOOLS, selected_folder, select_folder, tool_path
from video_tools import ToolPicker
from clip_studio import Studio, INK, PAPER, WHITE, MUTED
from pcvault_render import _temp_root, reap_workspaces, RenderCancelled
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


def setup_theme(root):
    style = ttk.Style(root)
    if "clam" in style.theme_names():
        style.theme_use("clam")
    color = "#087565"
    style.configure(".", background=PAPER, foreground=INK, bordercolor="#c7d4de", focuscolor=color,
                    lightcolor=PAPER, darkcolor=PAPER)
    style.configure("TLabelframe", relief="flat", background=PAPER)
    style.configure("TLabelframe.Label", foreground=MUTED, font="TkHeadingFont")
    style.configure("TButton", padding=(9, 5), background=WHITE, borderwidth=1, width=-1)
    style.map("TButton", background=[("active", "#e0f2ef"), ("disabled", "#edf2f5")],
              foreground=[("disabled", "#7b8c99")])
    style.configure("Action.TButton", background=color, foreground=WHITE)
    style.map("Action.TButton", background=[("active", INK), ("disabled", "#dce6eb")],
              foreground=[("disabled", MUTED), ("!disabled", WHITE)])
    style.configure("Treeview", background=WHITE, fieldbackground=WHITE, rowheight=29)
    style.configure("Treeview.Heading", padding=(4, 6), background="#dce6eb", foreground=INK)
    style.map("Treeview", background=[("selected", color)], foreground=[("selected", WHITE)])
    style.configure("TEntry", padding=4)
    style.configure("TCombobox", padding=3, arrowsize=14)


def draft_ids(store):
    folder = store.root / "drafts"
    if not folder.is_dir() or folder.is_symlink() or folder.is_junction():
        return set()
    try:
        return {p.stem for p in folder.glob("*.vbedit") if ID.fullmatch(p.stem) and p.is_file() and not p.is_symlink()}
    except OSError:
        return set()


class VaultWindow:
    def __init__(self, root):
        self.root = root
        root.title("VB PC Vault")
        setup_theme(root)
        root.geometry("990x700")
        root.minsize(780, 565)
        self.studio = self.demo_owner = None
        self.drafts = set()
        self.sort_column = None
        self.descending = False
        self.store = self.jobs = self.server = self.playback = None
        self.names = {}
        self.catalog_rows = []
        self.visible_rows = []
        self.busy = self.closing = self.in_action = False
        self.inbox = queue.SimpleQueue()
        self.render_cancel = None
        self.render_events = queue.SimpleQueue()
        self.next_refresh = 0
        self.folder = tk.StringVar(value=str(Path.home() / "VB-PC-Vault"))
        self.key_label = tk.StringVar(value="Locked")
        self.address = tk.StringVar()
        self.listener = tk.StringVar(value="Receiver off")
        self.status = tk.StringVar(value="Open a key backup or enter recovery words to unlock this PC vault.")
        header = tk.Frame(root, bg=INK, padx=18, pady=12)
        header.pack(fill="x")
        tk.Label(header, text="VB  /  PC Vault", font=("Helvetica", 15, "bold"), bg=INK, fg=WHITE).pack(side="left")
        tk.Label(header, textvariable=self.key_label, bg=INK, fg="#a8e8d9").pack(side="right")
        area = ttk.Frame(root, padding=(12, 10))
        area.pack(fill="both", expand=True)
        area.columnconfigure(0, weight=1)
        area.rowconfigure(2, weight=1)

        access = ttk.LabelFrame(area, text="Vault", padding=9)
        access.grid(row=0, column=0, sticky="ew")
        access.columnconfigure(0, weight=1)
        ttk.Entry(access, textvariable=self.folder, state="readonly").grid(row=0, column=0, sticky="ew")
        self.choose = ttk.Button(access, text="Choose folder...", command=self.choose_folder)
        self.choose.grid(row=0, column=1, padx=(8, 0))
        actions = ttk.Frame(access)
        actions.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(8, 0))
        self.file_key = self.button(actions, "Open key backup...", lambda: self.unlock(True))
        self.word_key = self.button(actions, "Enter recovery words...", lambda: self.unlock(False))
        self.lock = self.button(actions, "Lock", self.close_vault)
        self.try_demo = self.button(actions, "Try sample video", self.start_demo)
        self.file_key.configure(style="Action.TButton")
        self.video_tools = self.button(actions, "Video tools...", self.choose_tools)
        self.tools_status()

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
        self.only_drafts = tk.BooleanVar(value=False)
        self.draft_filter = ttk.Checkbutton(filters, text="Drafts only", variable=self.only_drafts, command=self.show_rows)
        self.draft_filter.pack(side="left", padx=(8, 0))
        self.count = tk.StringVar()
        ttk.Label(filters, textvariable=self.count).pack(side="left", padx=6)
        self.view = ttk.Treeview(library, columns=("kind", "edit", "id"), selectmode="browse")
        for column, label, size in (("#0", "Video", 255), ("kind", "Type", 130), ("edit", "Draft", 90), ("id", "Source / master ID", 270)):
            self.view.heading(column, text=label, anchor="w", command=lambda col=column: self.sort(col))
            self.view.column(column, width=size, minwidth=85, stretch=(column not in ("kind", "edit")))
        self.view.grid(row=1, column=0, sticky="nsew")
        bar = ttk.Scrollbar(library, command=self.view.yview)
        self.view.configure(yscrollcommand=bar.set)
        bar.grid(row=1, column=1, sticky="ns")
        self.view.bind("<<TreeviewSelect>>", lambda event: self.controls())
        tools = ttk.Frame(library)
        tools.grid(row=2, column=0, columnspan=2, sticky="ew", pady=(8, 0))
        self.register = self.button(tools, "Add PC video...", lambda: self.add_video(False))
        self.ingest = self.button(tools, "Import .vbv...", lambda: self.add_video(True))
        self.edit = self.button(tools, "Clip studio...", self.open_studio)
        self.edit.configure(style="Action.TButton")
        self.view.bind("<Double-1>", self.open_row)
        self.view.bind("<Return>", lambda _: self.edit.invoke())
        root.bind("<Control-f>", lambda _: self.focus_search())
        self.copy = self.button(tools, "Copy ID", self.copy_id)
        self.reload = self.button(tools, "Refresh", self.refresh)
        cut_tools = ttk.Frame(library)
        cut_tools.grid(row=3, column=0, columnspan=2, sticky="ew", pady=(6, 0))
        self.cut = self.button(cut_tools, "Make a cut...", self.make_cut)
        self.phone_copy = self.button(cut_tools, "Save encrypted phone copy...", self.save_phone_copy)
        self.play = self.button(cut_tools, "Play on this PC", self.toggle_playback)
        self.export = self.button(cut_tools, "Save video copy...", self.export_video_copy)
        self.query.trace_add("write", lambda *_: self.show_rows())
        self.kind.trace_add("write", lambda *_: self.show_rows())
        ttk.Label(area, textvariable=self.status, wraplength=770).grid(row=3, column=0, sticky="ew", pady=(8, 0))
        self.progress_box = ttk.Frame(area)
        self.progress_box.grid(row=4, column=0, sticky="ew", pady=(8, 0))
        self.cancel_button = ttk.Button(self.progress_box, text="Cancel render", command=self.cancel_render)
        self.cancel_button.pack(side="right")
        self.elapsed = ttk.Label(self.progress_box, width=10, anchor="center")
        self.elapsed.pack(side="right", padx=4)
        self.progress = ttk.Progressbar(self.progress_box, mode="determinate")
        self.progress.pack(side="left", fill="x", expand=True)
        self.progress_box.grid_remove()
        root.protocol("WM_DELETE_WINDOW", self.close_window)
        self.controls()
        self.poll_task = root.after(125, self.poll)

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
            self.video_tools: not self.server and not self.playback and not self.studio,
            self.try_demo: not unlocked, self.choose: not unlocked, self.file_key: not unlocked, self.word_key: not unlocked,
            self.lock: unlocked, self.listen: unlocked and not self.demo_owner,
            self.register: unlocked and not self.demo_owner, self.ingest: unlocked and not self.demo_owner,
            self.edit: unlocked and bool(ident), self.copy: unlocked and bool(ident) and not self.demo_owner, self.cut: unlocked and bool(ident),
            self.play: unlocked and (self.playback is not None or kind in ("Vault video", "PC master")),
            self.export: unlocked and kind in ("Vault video", "PC master"), self.phone_copy: unlocked and kind == "PC master" and not self.demo_owner,
            self.draft_filter: unlocked, self.reload: unlocked, self.search_box: unlocked, self.kind_box: unlocked,
        }
        for widget, allowed in enabled.items():
            widget.state(["!disabled" if allowed and not self.busy and not self.closing else "disabled"])
        self.lock.configure(text="End demo" if self.demo_owner else "Lock")
        self.host.configure(state="normal" if unlocked and not self.demo_owner and not self.server and not self.busy and not self.closing else "disabled")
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

    def cancel_render(self):
        if self.render_cancel:
            self.render_cancel.set()
            self.cancel_button.state(["disabled"])
            self.status.set("Canceling the render and cleaning up temporary files...")

    def _render_status(self):
        elapsed = int(time.monotonic() - self.render_start)
        self.elapsed.configure(text=f"{elapsed // 60}:{elapsed % 60:02d}")
        while not self.render_events.empty():
            count, total, stage = self.render_events.get()
            self.progress.configure(maximum=total, value=count)
            if not self.render_cancel.is_set():
                self.status.set(f"{stage}   /   {count} of {total} sections processed")
            if stage in ("Saving to vault", "Using saved copies"):
                self.cancel_button.state(["disabled"])

    def poll(self):
        if self.render_cancel:
            self._render_status()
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
                if self.render_cancel:
                    self.progress_box.grid_remove()
                    self.render_cancel = None
                if isinstance(error, RenderCancelled):
                    self.status.set("Render canceled. Your source and saved drafts are unchanged.")
                    self.refresh()
                elif error:
                    self.status.set(str(error) or "Operation failed.")
                    if not self.closing:
                        messagebox.showerror("VB PC Vault", str(error) or "Operation failed.", parent=self.root)
                else:
                    done(result)
                self.controls()
        if self.closing and not self.busy:
            if not self.server:
                self.end_demo()
                self.root.destroy()
                return
            self.stop_receiver()
        elif self.server and not self.busy and not self.in_action and time.monotonic() >= self.next_refresh:
            self.refresh()
        self.poll_task = self.root.after(125, self.poll)

    def tools_status(self):
        missing = [name for name in TOOLS if not tool_path(name)]
        self.video_tools.configure(text="Set up video tools..." if missing else "Video tools...")
        if missing and not self.store:
            self.status.set("Missing " + ", ".join(missing) + ". Choose Set up video tools to edit or play movies. "
                            "Vault transfers are still available.")
        return missing

    def choose_tools(self):
        if self.server or self.playback or self.studio or self.busy:
            return
        picker = ToolPicker(self.root, selected_folder())
        if picker.result is None:
            return
        try:
            select_folder(picker.result or None)
        except (ValueError, OSError):
            self.status.set("Could not open that FFmpeg folder. The existing choice is unchanged.")
            return
        missing = self.tools_status()
        if missing:
            self.status.set("Missing " + ", ".join(missing) + ". Choose a full build in Set up video tools.")
        else:
            self.status.set("Video programs located for this session." +
                            ("" if self.store else " Choose Try sample video to test editing."))

    def start_demo(self):
        if self.store or self.busy:
            return

        def show(sample):
            self.demo_owner, self.store, self.jobs, ident = sample
            self.before_demo = self.folder.get()
            self.folder.set("Temporary sample only. Drafts and renders are removed when the demo ends.")
            self.key_label.set("Demo  /  No vault key needed")
            self.listener.set("Disabled in demo")
            self.status.set("Choose Clip studio and Add all to try three saved clips. No phone or personal vault is connected.")
            self.refresh(focus=ident)
        self.task("Creating a sample movie on this PC...", make_demo, show)

    def end_demo(self):
        if self.demo_owner:
            owner, self.demo_owner = self.demo_owner, None
            self.folder.set(self.before_demo)
            self.listener.set("Receiver off")
            try:
                owner.cleanup()
            except OSError:
                messagebox.showwarning("End demo", "Some temporary sample files could not be removed.", parent=self.root)

    def choose_folder(self):
        chosen = filedialog.askdirectory(parent=self.root, title="Choose a private PC vault folder")
        if chosen:
            self.folder.set(chosen)

    def unlock(self, use_file):
        if use_file:
            path = filedialog.askopenfilename(parent=self.root, title="Open the phone's key backup", filetypes=[("VB key backup", "*.vbkey"), ("All files", "*")])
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
            cleanup_error = False
            scratch = _temp_root()
            try:
                if scratch.is_dir() and not scratch.is_symlink() and not scratch.is_junction():
                    reap_workspaces(scratch)
            except OSError:
                cleanup_error = True
            return VaultStore(folder, key), CutJobs(folder / "edits", key), local_addresses(), cleanup_error
        def opened(result):
            self.store, self.jobs, addresses, cleanup_error = result
            self.key_label.set("Key " + fingerprint(self.store.key))
            self.host.configure(values=addresses)
            self.address.set(addresses[0])
            self.status.set("Double-click a video to edit it, or start the receiver to accept a phone upload.")
            if cleanup_error:
                messagebox.showwarning("Render cleanup", "Could not finish cleaning temporary video files from an earlier render.", parent=self.root)
            self.refresh()
        self.task("Opening vault...", open_vault, opened)

    def refresh(self, focus=None):
        if not self.store:
            return
        self.next_refresh = time.monotonic() + 8
        store, jobs, names = self.store, self.jobs, self.names.copy()
        def show(snapshot):
            rows, drafts = snapshot
            if drafts != self.drafts:
                self.visible_rows = None
                self.drafts = drafts
            self.catalog_rows = rows
            for _, title, ident in rows:
                if title not in ("Unavailable encrypted video", "Unavailable registered video"):
                    self.names[ident] = title
            if focus:
                self.only_drafts.set(False)
                self.query.set("")
                self.kind.set("All types")
            self.show_rows(focus)
        self.task(None, lambda: (catalog(store, jobs, names), draft_ids(store)), show)

    def sort(self, column):
        self.descending = not self.descending if self.sort_column == column else column == "edit"
        self.sort_column = column
        for col, title in (("#0", "Video"), ("kind", "Type"), ("edit", "Draft"), ("id", "Source / master ID")):
            marker = ("  -" if self.descending else "  +") if col == column else ""
            self.view.heading(col, text=title + marker)
        self.show_rows()

    def show_rows(self, focus=None):
        rows = filter_catalog(self.catalog_rows, self.query.get(), self.kind.get())
        if self.only_drafts.get():
            rows = [row for row in rows if row[2] in self.drafts]
        if self.sort_column is not None:
            def value(row):
                kind, name, ident = row
                field = {"#0": name.casefold(), "kind": kind, "id": ident, "edit": ident in self.drafts}
                return field[self.sort_column], name.casefold(), ident
            rows.sort(key=value, reverse=self.descending)
        self.count.set(f"{len(rows)} of {len(self.catalog_rows)}" if self.store else "")
        if rows != self.visible_rows:
            previous = self.view.selection()
            self.visible_rows = rows
            items = self.view.get_children()
            if items:
                self.view.delete(*items)
            for kind, title, ident in rows:
                row = kind + ":" + ident
                self.view.insert("", "end", iid=row, text=title, values=(kind, "Saved" if ident in self.drafts else "", ident))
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
        self.task("Verifying encrypted video..." if encrypted else "Identifying the PC video...", lambda: function(Path(source)), added)

    def copy_id(self):
        kind, ident = self.selected()
        if ident:
            self.root.clipboard_clear()
            self.root.clipboard_append(ident)
            self.status.set("Copied " + kind.lower() + " ID.")

    def toggle_receiver(self):
        if self.demo_owner:
            return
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
        self.task("Starting receiver...", start, started)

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
        self.task("Stopping receiver after active transfers and cuts finish...", stop, stopped)

    def focus_search(self):
        if self.store and not self.studio:
            self.search_box.focus_set()
            self.search_box.select_range(0, "end")
        return "break"

    def open_row(self, event):
        row = self.view.identify_row(event.y)
        if row and self.view.identify_region(event.x, event.y) in ("tree", "cell"):
            self.view.selection_set(row)
            self.controls()
            self.edit.invoke()
            return "break"

    def open_studio(self):
        kind, ident = self.selected()
        if not ident or self.busy or self.studio or self.closing or not self.store:
            return
        self.stop_playback()
        store, jobs = self.store, self.jobs
        try:
            title = self.names.get(ident, "Selected video")
            if self.demo_owner:
                title = "Temporary demo  /  " + title
            self.studio = Studio(self.root, store, jobs, ident, title,
                                 kind == "PC source", demo=bool(self.demo_owner))
            self.root.wait_window(self.studio)
            result = self.studio.result
        finally:
            self.studio = None
            self.controls()
        if result is None or self.closing:
            if not self.closing:
                self.refresh()
            return
        ranges, height, labels, mute = result
        self.render_cancel = cancel = threading.Event()
        self.render_events = events = queue.SimpleQueue()
        self.render_start = time.monotonic()
        self.progress.configure(maximum=len(ranges), value=0)
        self.elapsed.configure(text="0:00")
        self.cancel_button.state(["!disabled"])
        self.progress_box.grid()
        job_id = secrets.token_hex(16)

        def render():
            try:
                path = jobs.run_sequence(store, ident, job_id, ranges, android_height=height, names=labels,
                                         progress=lambda *event: events.put(event), cancel=cancel, mute=mute)
            except Busy:
                raise ValueError("Another job is rendering. Reopen your draft when it finishes.") from None
            except ChangedSource:
                raise ValueError("This PC video changed. Register the new file to edit it.") from None
            master_id = (path.parent / "master-id").read_text(encoding="ascii").strip()
            try:
                jobs.remember_desktop_phone_height(height)
            except OSError:
                return master_id, False
            return master_id, True

        def rendered(result):
            master_id, remembered = result
            self.status.set("Sample render ready. Choose Play on this PC to review it." if self.demo_owner else
                            f"Sequence saved. Select Save encrypted phone copy to transfer the {height}p version.")
            if not remembered:
                self.status.set(self.status.get() + " The phone size preference could not be saved.")
            self.refresh(focus=master_id)

        self.task(f"Rendering {len(ranges)} sections into an encrypted master and phone copy...", render, rendered)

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
        self.task("Reading saved clip times...", read_clips, opened)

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
            self.task("Copying and verifying encrypted video...", lambda: export_phone_copy(jobs, ident, Path(dest)),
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

        self.task("Starting private playback...", lambda: Playback(store, ident), started)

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
        self.end_demo()
        self.names.clear()
        self.only_drafts.set(False)
        self.drafts.clear()
        self.catalog_rows = []
        self.query.set("")
        self.kind.set("All types")
        self.show_rows()
        self.key_label.set("Locked")
        self.address.set("")
        self.status.set("Vault locked.")
        self.controls()

    def close_window(self):
        if self.studio:
            self.studio.lift()
            return
        if self.render_cancel and not self.render_cancel.is_set():
            if not messagebox.askokcancel("Close PC Vault", "Cancel the active render and close when cleanup finishes?",
                                          parent=self.root):
                return
            self.cancel_render()
        self.stop_playback()
        self.closing = True
        self.controls()


if __name__ == "__main__":
    if getattr(sys, "frozen", False):
        tools = Path(sys.executable).resolve().parent / "ffmpeg" / "bin"
        if tools.is_dir():
            os.environ["PATH"] = os.pathsep.join([str(tools), os.environ.get("PATH") or os.defpath])
    window = tk.Tk()
    VaultWindow(window)
    window.mainloop()
