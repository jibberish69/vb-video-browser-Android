"""Desktop visual clip editor. Tk owns widgets, Session owns the media reader."""
import queue
from dataclasses import replace

from scene_review import ReviewScenes
from studio_tools import ScanOptions, Scanning, History
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk

from clip_time import clock_time, parse_time, saved_clip_choices
from pcvault_crypto import read_metadata
from pcvault_story import Part, Story
from studio_session import (ACCENTS, HEIGHTS, JUMPS, LENGTHS, ZOOMS, Preferences,
                            Session, at_pixel, viewport)


INK, PAPER, MUTED = "#162c3e", "#f0f4f7", "#526579"
WHITE, GOLD = "#ffffff", "#f7bb55"


def button(parent, label, action, *, primary=False, right=False):
    btn = ttk.Button(parent, text=label, command=action, width=-1,
                     style="Main.Studio.TButton" if primary else "Studio.TButton")
    btn.pack(side="right" if right else "left", padx=(0, 4))
    return btn


def label(parent, text="", *, variable=None, heading=False):
    return ttk.Label(parent, text=text, textvariable=variable,
                     style="Head.Studio.TLabel" if heading else "Studio.TLabel")


def line(parent, **pack):
    frame = ttk.Frame(parent, style="Studio.TFrame")
    frame.pack(fill="x", **pack)
    return frame


def install_style(owner, color):
    style = ttk.Style(owner)
    style.configure("Studio.TFrame", background=WHITE)
    style.configure("Studio.TLabel", background=WHITE, foreground=MUTED)
    style.configure("Head.Studio.TLabel", foreground=INK, font=("Helvetica", 11, "bold"))
    style.configure("Studio.TButton", padding=(7, 5))
    style.configure("Main.Studio.TButton", background=color, foreground=WHITE)
    style.map("Main.Studio.TButton", background=[("disabled", "#d5dfe6"), ("active", INK)],
              foreground=[("disabled", MUTED), ("!disabled", WHITE)])
    # Windows' native themes paint over a ttk button's background.
    if style.theme_use() in ("vista", "xpnative", "winnative", "aqua"):
        style.map("Main.Studio.TButton", foreground=[])
        style.configure("Main.Studio.TButton", foreground=INK)
    style.configure("Studio.Treeview", rowheight=30, background=WHITE, foreground=INK)
    style.map("Studio.Treeview", background=[("selected", color)], foreground=[("selected", WHITE)])


class Settings(simpledialog.Dialog):
    def __init__(self, parent, preferences):
        self.prefs = preferences
        super().__init__(parent, title="Clip studio settings")

    def body(self, frame):
        self.items = {}
        for idx, (key, title, options) in enumerate((
            ("jump", "Arrow key jump (seconds)", JUMPS), ("next_length", "New clip length (seconds)", LENGTHS),
            ("phone", "Phone copy (maximum height)", HEIGHTS), ("accent", "Timeline color", tuple(ACCENTS)),
        )):
            ttk.Label(frame, text=title).grid(row=idx, column=0, sticky="w", pady=5)
            box = ttk.Combobox(frame, state="readonly", values=options, width=10)
            box.set(getattr(self.prefs, key))
            box.grid(row=idx, column=1, sticky="e", padx=8)
            self.items[key] = box
        for idx, (key, title) in enumerate((("loop", "Loop previews until I press Stop"),
                                           ("auto_save", "Save my encrypted draft after each list change")), 4):
            value = tk.BooleanVar(self, value=getattr(self.prefs, key))
            self.items[key] = value
            ttk.Checkbutton(frame, text=title, variable=value).grid(
                row=idx, columnspan=2, sticky="w", pady=5)
        ttk.Separator(frame).grid(row=6, columnspan=2, sticky="ew", pady=8)
        ttk.Label(frame, text="Keyboard shortcuts", font=("Helvetica", 10, "bold")).grid(
            row=7, columnspan=2, sticky="w")
        for idx, (keys, action) in enumerate((
            ("Left / Right", "Jump backward or forward"), ("Shift + Left / Right", "Step by a nominal frame"),
            ("I / O", "Mark the start or end"), ("Space / Escape", "Preview selection or stop"),
            ("Ctrl + Enter", "Add to sequence"), ("Ctrl + Z / Y", "Undo or redo a list change"),
            ("Ctrl + S", "Save encrypted draft"),
        ), 8):
            ttk.Label(frame, text=keys).grid(row=idx, column=0, sticky="w", pady=2)
            ttk.Label(frame, text=action).grid(row=idx, column=1, sticky="w")
        return self.items["jump"]

    def apply(self):
        values = {k: v.get() for k, v in self.items.items()}
        for key in ("phone", "jump", "next_length"):
            values[key] = int(values[key])
        self.result = replace(self.prefs, **values)


class Studio(tk.Toplevel):
    def __init__(self, parent, store, jobs, ident, title, registered, *, demo=False):
        super().__init__(parent)
        self.title("VB PC Vault  /  Clip studio")
        self.transient(parent)
        self.configure(bg=PAPER)
        self.geometry(f"{min(1140, self.winfo_screenwidth()-24)}x{min(755, self.winfo_screenheight()-80)}")
        self.minsize(930, 610)
        self.protocol("WM_DELETE_WINDOW", self.close)
        self.result = None
        self.ident, self.store = ident, store
        self.demo = demo
        self.jobs = jobs
        self.settings = Preferences.load(store.root)
        # Preserve Clip Studio defaults on first run. Both editors can then
        # share the PC-wide limit introduced by the 4.20 recovery branch.
        if (jobs.root / "desktop-phone-height").is_file():
            self.settings = replace(self.settings, phone=jobs.desktop_phone_height())
        self.scanning = self.tile_timer = self.tile_key = None
        self.thumbnails = []
        self.show_film = tk.BooleanVar(self, self.settings.filmstrip)
        self.mute = tk.BooleanVar(self, False)
        self.archive = None
        self.accent = ACCENTS[self.settings.accent]
        self.story = self.drafts = self.baseline = None
        self.new_clip = False
        self.selected_index = -1
        self.saved_parts = ()
        self.closing = self.playing = False
        self.position = self.ticket = 0
        self.drag = self.timer = self.photo = None
        self.status = tk.StringVar(self, "Verifying the source and reading its timeline...")
        self.start = tk.StringVar(self)
        self.end = tk.StringVar(self)
        self.name = tk.StringVar(self)
        self.repeat = tk.StringVar(self, "1")
        self.zoom = tk.StringVar(self, "Fit")
        self.summary = tk.StringVar(self)
        self.current = tk.StringVar(self)
        self.clip_length = tk.StringVar(self)
        for field in (self.name, self.repeat, self.start, self.end):
            field.trace_add("write", lambda *_: self._draft_label())
        self.draft_state = tk.StringVar(self)
        self.choices = []
        if not registered:
            try:
                with store.path_for(ident).open("rb") as data:
                    self.choices = saved_clip_choices(read_metadata(store.key, data))
            except (OSError, ValueError, KeyError):
                pass
        install_style(self, self.accent)
        self._build(title)
        self.bind("<KeyPress>", self._key)
        self.grab_set()
        self.session = Session(store, jobs, ident)
        self.after(30, self._poll)

    def _build(self, title):
        top = tk.Frame(self, bg=INK, padx=14, pady=10)
        top.pack(fill="x")
        tk.Label(top, text="Clip studio", bg=INK, fg=WHITE,
                 font=("Helvetica", 15, "bold")).pack(side="left")
        self.prefs_button = button(top, "Settings & keys", self.preferences, right=True)
        tk.Label(top, textvariable=self.draft_state, bg=INK, fg="#a8e8d9").pack(side="right", padx=12)
        tk.Label(top, text="  /  " + title, bg=INK, fg="#cedae5", anchor="w", width=1).pack(
            side="left", padx=6, fill="x", expand=True)
        foot = ttk.Frame(self, style="Studio.TFrame", padding=(12, 9))
        foot.pack(side="bottom", fill="x")
        self.render_button = button(foot, "Render sequence", self.render, right=True, primary=True)
        self.save_button = button(foot, "Save draft", self.save, right=True)
        button(foot, "Close", self.close, right=True)
        label(foot, variable=self.status).pack(side="left", fill="x", expand=True)
        foot.winfo_children()[-1].configure(wraplength=490)
        self.cover = tk.Label(self, bg=PAPER, fg=MUTED, text="Opening video...", font=("Helvetica", 13))
        self.cover.pack(fill="both", expand=True)
        self.body = tk.Frame(self, bg=PAPER)
        self.body.columnconfigure(0, weight=6, uniform="columns")
        self.body.columnconfigure(1, weight=5, uniform="columns")
        self.body.rowconfigure(0, weight=1)
        self.left = ttk.Frame(self.body, style="Studio.TFrame", padding=12)
        self.left.grid(row=0, column=0, sticky="nsew", padx=(0, 5))
        self.right = ttk.Frame(self.body, style="Studio.TFrame", padding=12)
        self.right.grid(row=0, column=1, sticky="nsew", padx=(5, 0))
        self._build_monitor()
        self._build_sequence()
        for control in (self.save_button, self.render_button, self.prefs_button):
            control.state(["disabled"])

    def _build_monitor(self):
        box = self.left
        self.screen = tk.Canvas(box, bg="#0b1621", height=100, width=100, highlightthickness=0)
        self.screen.pack(fill="both", expand=True)
        self.screen.bind("<Configure>", lambda _: self._frame())
        transport = line(box, pady=(6, 0))
        label(transport, variable=self.current, heading=True).pack(side="left")
        zoom = ttk.Combobox(transport, width=7, textvariable=self.zoom, values=tuple(ZOOMS), state="readonly")
        zoom.pack(side="right")
        ttk.Checkbutton(transport, text="Frames", variable=self.show_film, command=self.toggle_film).pack(
            side="left", padx=8)
        label(transport, "Zoom  ").pack(side="right")
        zoom.bind("<<ComboboxSelected>>", lambda _: self._draw())
        self.film = tk.Canvas(box, height=46, width=80, highlightthickness=0, bg="#132635", cursor="hand2")
        self.film.bind("<Button-1>", self._jump_thumbnail)
        self.film.bind("<Configure>", lambda _: self._schedule_tiles())
        self.track = tk.Canvas(box, height=58, width=100, bg=WHITE, highlightthickness=0, cursor="crosshair")
        self.track.pack(fill="x")
        self.track.bind("<Configure>", lambda _: self._draw())
        self.track.bind("<Button-1>", self._press)
        self.track.bind("<B1-Motion>", self._motion)
        self.track.bind("<ButtonRelease-1>", self._release)
        nav = line(box)
        self.back = button(nav, "-5s", lambda: self.seek(self.position - self.settings.jump * 1000))
        button(nav, "-1f", lambda: self.seek(self.position - self.frame_ms))
        button(nav, "+1f", lambda: self.seek(self.position + self.frame_ms))
        self.forward = button(nav, "+5s", lambda: self.seek(self.position + self.settings.jump * 1000))
        self.stop_button = button(nav, "Stop", self.stop, right=True)
        button(nav, "Preview clip", self.preview_clip, right=True)
        readout = line(box, pady=(10, 5))
        label(readout, "Selection", heading=True).pack(side="left")
        label(readout, variable=self.clip_length).pack(side="right")
        self.find = button(readout, "Find scenes...", self.find_scenes, right=True)
        bounds = line(box)
        for text, var in (("In", self.start), ("Out", self.end)):
            button(bounds, "Set " + text, lambda v=var: self._mark(v))
            entry = ttk.Entry(bounds, textvariable=var, width=12)
            entry.pack(side="left", fill="x", expand=True, padx=(0, 5))
            entry.bind("<Return>", lambda _, v=var: self.go_to(v))
            var.trace_add("write", lambda *_: self._draw())
        button(bounds, "Full", self.full_range)
        fields = line(box, pady=7)
        label(fields, "Name").pack(side="left")
        ttk.Entry(fields, textvariable=self.name, width=10).pack(side="left", fill="x", expand=True, padx=6)
        label(fields, "Plays").pack(side="left")
        ttk.Spinbox(fields, textvariable=self.repeat, width=3, from_=1, to=9, state="readonly").pack(
            side="left", padx=(6, 0))
        actions = line(box)
        button(actions, "Next range", self.next_range)
        button(actions, "Reset", self.reset_selection)
        self.update_button = button(actions, "Update clip", self.update_part, right=True)
        button(actions, "Add clip", self.add, primary=True, right=True)

    def _build_sequence(self):
        box = self.right
        row = line(box)
        label(row, "Sequence", heading=True).pack(side="left")
        self.redo_button = button(row, "Redo", lambda: self.change("redo"), right=True)
        self.undo_button = button(row, "Undo", lambda: self.change("undo"), right=True)
        self.copies = ttk.Menubutton(row, text="Versions")
        self.copies.pack(side="right", padx=4)
        menu = tk.Menu(self.copies, tearoff=False)
        menu.add_command(label="Earlier drafts...", command=self.history)
        menu.add_separator()
        menu.add_command(label="Save encrypted copy...", command=self.backup)
        menu.add_command(label="Restore encrypted copy...", command=self.restore_copy)
        self.copy_menu = menu
        self.copies.configure(menu=menu)
        if self.demo:
            menu.entryconfigure(2, state="disabled")
            menu.entryconfigure(3, state="disabled")
        if self.choices:
            row = line(box, pady=(8, 0))
            label(row, "Saved clips").pack(side="left")
            self.clip_choice = ttk.Combobox(row, state="readonly", width=10)
            self.clip_choice.pack(side="left", fill="x", expand=True, padx=5)
            self.clip_choice.bind("<<ComboboxSelected>>", self.pick_clip)
            self.import_button = button(row, "Add all", self.import_all)
        label(line(box, pady=(8, 4)), variable=self.summary).pack(side="left")
        self.strip = tk.Canvas(box, height=20, width=100, bg="#e1ebef", highlightthickness=0, cursor="hand2")
        self.strip.pack(fill="x", pady=(0, 8))
        self.strip.bind("<Configure>", lambda _: self._strip())
        self.strip.bind("<Button-1>", self._locate)
        panel = ttk.Frame(box, style="Studio.TFrame")
        panel.pack(fill="both", expand=True)
        self.view = ttk.Treeview(panel, columns=("num", "title", "duration", "plays"), show="headings",
                                 height=4, selectmode="browse", style="Studio.Treeview")
        for col, text, w in (("num", "#", 34), ("title", "Clip", 85), ("duration", "Length", 95), ("plays", "Plays", 53)):
            self.view.heading(col, text=text, anchor="w")
            self.view.column(col, width=w, minwidth=28, stretch=col == "title")
        scroll = ttk.Scrollbar(panel, command=self.view.yview)
        scroll.pack(side="right", fill="y")
        self.view.configure(yscrollcommand=scroll.set)
        self.view.pack(fill="both", expand=True)
        self.view.bind("<<TreeviewSelect>>", self._select)
        self.empty = tk.Label(panel, bg=WHITE, fg=MUTED, justify="center",
                              text="Set In and Out, then add a clip.\n\nTo remove scenes, add the unwanted\nsections and choose Keep gaps.")
        switches = line(box, pady=(8, 6))
        self.moves = {}
        for name, op in (("Up", "up"), ("Down", "down"), ("Duplicate", "duplicate"),
                         ("Split here", "split"), ("Remove", "delete")):
            self.moves[op] = button(switches, name, lambda key=op: self.change(key))
        row = line(box)
        self.invert = button(row, "Keep gaps", lambda: self.change("invert"))
        self.clear = button(row, "Clear", lambda: self.change("clear"))
        self.review = button(row, "Play sequence", self.play_sequence, right=True)
        options = line(box, pady=(9, 0))
        ttk.Checkbutton(options, text="Mute both exports", variable=self.mute,
                        command=self._export_status).pack(side="left")
        self.loop = tk.BooleanVar(self, self.settings.loop)
        ttk.Checkbutton(options, text="Loop previews", variable=self.loop,
                        command=self._loop_changed).pack(side="right")

    def _poll(self):
        while True:
            try:
                kind, *data = self.session.events.get_nowait()
            except queue.Empty:
                break
            if kind == "closed":
                self.session.thread.join()
                if self.timer:
                    self.after_cancel(self.timer)
                if self.tile_timer:
                    self.after_cancel(self.tile_timer)
                if self.scanning:
                    self.scanning.finish()
                self.thumbnails.clear()
                self.photo = None
                self.destroy()
                return
            if self.closing:
                continue
            if kind == "ready":
                self._ready(*data)
            elif kind == "thumbnails":
                self._tiles_ready(*data)
            elif kind == "scenes":
                self._scanned(*data)
            elif kind == "failure":
                messagebox.showerror("Clip studio", data[0], parent=self)
            elif kind in ("frame", "frame_error") and data[0] == self.ticket:
                self.screen.delete("all")
                if kind == "frame":
                    self.photo = tk.PhotoImage(master=self, data=data[1], format="PPM")
                    self.screen.create_image(self.screen.winfo_width() // 2, self.screen.winfo_height() // 2,
                                             image=self.photo)
                else:
                    self.screen.create_text(self.screen.winfo_width() // 2, self.screen.winfo_height() // 2,
                                            text=data[1], fill=WHITE, width=330)
            elif kind == "playing":
                self.playing = True
                self.status.set(f"Playing section {data[0]} of {data[1]}. Use Stop here to end the preview.")
                self.stop_button.state(["!disabled"])
            elif kind == "stopped":
                self.playing = False
                self.status.set(data[0])
                self.stop_button.state(["disabled"])
        self.after(35, self._poll)

    def _ready(self, duration, frame_ms, drafts, restored, warning):
        self.duration, self.frame_ms, self.archive = duration, frame_ms, drafts
        self.drafts = None if warning else drafts
        self.story = restored or Story(duration)
        self.saved_parts = self.story.parts
        self.has_saved = restored is not None
        self.cover.pack_forget()
        self.body.pack(fill="both", expand=True, padx=10, pady=10)
        if self.choices:
            self.choices = [c for c in self.choices if c[2] <= duration]
            self.clip_choice.set("Choose a saved clip")
            self.clip_choice.configure(values=[c[0] for c in self.choices])
            if not self.choices:
                self.import_button.state(["disabled"])
        self.prefs_button.state(["!disabled"])
        if not drafts:
            self.copies.state(["disabled"])
        self.stop_button.state(["disabled"])
        self._apply_settings()
        self._rebuild(0)
        self._layout_film()
        self.status.set(warning or ("Encrypted draft restored." if restored else
                                   "Drag the playhead or In and Out handles. Press I or O to mark a boundary."))
        self.view.focus_set()

    def _apply_settings(self):
        self.accent = ACCENTS[self.settings.accent]
        install_style(self, self.accent)
        self.back.configure(text=f"-{self.settings.jump}s")
        self.forward.configure(text=f"+{self.settings.jump}s")
        self.loop.set(self.settings.loop)
        self.render_button.configure(text=f"Render sequence  ·  {self.settings.phone}p")
        self._strip()
        self._draw()

    def preferences(self):
        dialog = Settings(self, self.settings)
        self.grab_set()
        if dialog.result:
            self.settings = dialog.result
            self._apply_settings()
            try:
                self.settings.save(self.store.root)
                self.jobs.remember_desktop_phone_height(self.settings.phone)
            except OSError:
                self.status.set("Settings applied for this session only. The preferences file was unavailable.")
            else:
                self.status.set("Studio settings saved for this vault.")

    def _save_options(self, **changes):
        self.settings = replace(self.settings, **changes)
        try:
            self.settings.save(self.store.root)
        except OSError:
            self.status.set("These settings will last for this session only.")

    def _export_status(self):
        self.status.set("Both outputs will be silent. Preview still plays the original audio."
                        if self.mute.get() else "Both outputs will keep the original audio when available.")

    def _loop_changed(self):
        self._save_options(loop=self.loop.get())
        self.status.set("Looping will apply to the next preview." if self.loop.get() else
                        "Looping off. Start a new preview to use this setting.")

    def toggle_film(self):
        self._save_options(filmstrip=self.show_film.get())
        self._layout_film()

    def _layout_film(self):
        if self.show_film.get():
            self.film.pack(fill="x", before=self.track, pady=(5, 0))
            self._schedule_tiles()
        else:
            self.film.pack_forget()
            self._forget_tiles()

    def _forget_tiles(self):
        if self.tile_timer:
            self.after_cancel(self.tile_timer)
            self.tile_timer = None
        self.session.cancel_thumbnails()
        self.tile_key = None
        self.film.delete("all")
        self.thumbnails.clear()

    def _schedule_tiles(self):
        if self.closing or not self.story or not self.show_film.get() or self.scanning:
            return
        width = self.film.winfo_width()
        if width < 100:
            return
        key = (*self.bounds, width)
        if key == self.tile_key:
            return
        self._forget_tiles()
        self.tile_key = key
        self.film.create_text(width // 2, 23, text="Sampling frames...", fill=WHITE)
        self.tile_timer = self.after(310, self._load_tiles)

    def _load_tiles(self):
        self.tile_timer = None
        if self.closing or not self.tile_key:
            return
        start, end, width = self.tile_key
        count = min(14, max(1, width // 72))
        self.session.filmstrip(self.tile_key, start, end, count, width // count - 2, 46)

    def _tiles_ready(self, key, pictures, error):
        if key != self.tile_key:
            return
        self.film.delete("all")
        self.thumbnails.clear()
        if not pictures:
            self.film.create_text(key[2] // 2, 23, text=error or "Frames unavailable", fill=WHITE, width=key[2]-8)
            return
        for i, (time_ms, ppm) in enumerate(pictures):
            img = tk.PhotoImage(master=self, data=ppm, format="PPM")
            self.thumbnails.append((time_ms, img))
            self.film.create_image(round((i + .5) * key[2] / len(pictures)), 23, image=img)

    def _jump_thumbnail(self, event):
        if self.thumbnails:
            idx = min(len(self.thumbnails)-1, max(0, event.x * len(self.thumbnails) // self.film.winfo_width()))
            self.seek(self.thumbnails[idx][0])
            self.track.focus_set()

    def find_scenes(self):
        if self.closing or self.scanning:
            return
        try:
            selection = self._bounds()
        except ValueError:
            selection = None
        options = ScanOptions(self, self.duration, selection, self.settings).result
        self.grab_set()
        if options:
            self._scan(*options)

    def _scan(self, start, end, sensitivity, minimum):
        if self.playing:
            self.stop()
        self._save_options(sensitivity=sensitivity, minimum_ms=minimum)
        self._forget_tiles()
        cancel = self.session.scan(start, end, sensitivity, minimum)
        self.scanning = Scanning(self, cancel, start, end)

    def _scanned(self, bounds, cuts, error):
        if not self.scanning:
            return
        canceled = self.scanning.cancel.is_set()
        self.scanning.finish()
        self.scanning = None
        self._schedule_tiles()
        if canceled or error:
            self.status.set("Scan canceled. Your sequence is unchanged." if canceled else error)
            return
        if not cuts:
            self.status.set("No scene changes found. Try higher sensitivity or a shorter minimum length.")
            return
        result = ReviewScenes(self, *bounds, cuts, len(self.story.ranges)).result
        self.grab_set()
        if not result:
            self.status.set("No scenes added.")
            return
        mode, parts = result
        if self._pending() and not messagebox.askokcancel(
                "Apply scenes", "Applying scenes will reset the current selection fields. Continue?", parent=self):
            return
        try:
            index = len(self.story.parts) if mode == "append" else 0
            if mode == "append":
                self.story.extend(parts)
            else:
                self.story.restore(Story(self.duration, parts))
            self._changed(index)
        except ValueError as error:
            self.status.set(str(error))

    def _key(self, event):
        if not self.story or self.closing or self.scanning:
            return
        key = event.keysym.lower()
        typing = event.widget.winfo_class() in ("TEntry", "TCombobox", "TSpinbox")
        if event.state & 4:
            action = {"s": self.save, "return": self.add, "z": lambda: self.change("undo"),
                      "y": lambda: self.change("redo")}.get(key)
        elif key == "escape":
            action = self.stop
        elif typing or (key == "space" and event.widget.winfo_class() in ("TButton", "TCheckbutton", "TMenubutton")):
            return
        elif key in ("left", "right"):
            unit = self.frame_ms if event.state & 1 else self.settings.jump * 1000
            self.seek(self.position + (unit if key == "right" else -unit))
            return "break"
        else:
            action = {"space": self.stop if self.playing else self.preview_clip,
                      "i": lambda: self._mark(self.start), "o": lambda: self._mark(self.end),
                      "delete": lambda: self.change("delete")}.get(key)
        if action:
            action()
            return "break"

    def _frame(self):
        if not self.story or self.closing:
            return
        self.ticket += 1
        if self.timer:
            self.after_cancel(self.timer)
        self.timer = self.after(55, self._request)

    def _request(self):
        self.timer = None
        if not self.closing:
            w, h = self.screen.winfo_width(), self.screen.winfo_height()
            if min(w, h) >= 2:
                self.session.seek(self.ticket, self.position, min(w, 1920), min(h, 1080))

    def seek(self, ms):
        self.position = min(max(0, ms), self.duration)
        self.current.set(f"{clock_time(self.position)}  /  {clock_time(self.duration)}")
        self._draw()
        self._frame()

    def _draw(self):
        if not self.story or self.closing:
            return
        track = self.track
        track.delete("all")
        self.bounds = self.drag[1] if self.drag else viewport(self.duration, self.position, self.zoom.get())
        self._schedule_tiles()
        a, b = self.bounds
        w = max(1, track.winfo_width() - 22)
        x = lambda ms: 11 + round(w * (ms - a) / (b - a))
        track.create_rectangle(11, 13, w + 11, 30, fill="#dfe9f0", width=0)
        for p in self.story.parts:
            if p.start < b and p.end > a:
                track.create_rectangle(x(max(p.start, a)), 33, x(min(p.end, b)), 36, fill=INK, width=0)
        self.handles = {}
        try:
            start, end = self._bounds()
        except ValueError:
            self.clip_length.set("Check In and Out")
        else:
            self.clip_length.set(clock_time(end - start))
            if start < b and end > a:
                track.create_rectangle(x(max(start, a)), 13, x(min(end, b)), 30, fill=self.accent, width=0)
            for key, pos in (("in", start), ("out", end)):
                if a <= pos <= b:
                    point = x(pos)
                    self.handles[key] = point
                    track.create_rectangle(point - 5, 9, point + 5, 33, fill=INK, width=0)
                    track.create_line(point, 14, point, 28, fill=WHITE)
        for time, side in ((a, "w"), (b, "e")):
            track.create_text(x(time), 47, text=clock_time(time), anchor=side, fill=MUTED)
        px = x(self.position)
        track.create_line(px, 6, px, 38, fill=GOLD, width=3)
        track.create_polygon(px - 6, 2, px + 6, 2, px, 10, fill=GOLD)

    def _press(self, event):
        self.track.focus_set()
        mode = "seek"
        if 9 <= event.y <= 33 and self.handles:
            closest = min(self.handles, key=lambda key: abs(event.x - self.handles[key]))
            if abs(event.x - self.handles[closest]) <= 7:
                mode = closest
        self.drag = mode, self.bounds
        self._motion(event)

    def _motion(self, event):
        if not self.drag:
            return
        mode, window = self.drag
        ms = at_pixel(event.x - 11, self.track.winfo_width() - 22, window)
        if mode == "in":
            ms = min(ms, parse_time(self.end.get()) - 1)
            self.start.set(clock_time(ms))
        if mode == "out":
            ms = max(ms, parse_time(self.start.get()) + 1)
            self.end.set(clock_time(ms))
        self.seek(ms)

    def _release(self, event):
        self.drag = None
        self._draw()

    def _bounds(self):
        a, b = parse_time(self.start.get()), parse_time(self.end.get())
        if not 0 <= a < b <= self.duration:
            raise ValueError("Set In before Out, within this video.")
        return a, b

    def _part(self):
        a, b = self._bounds()
        return Part(a, b, self.name.get().strip(), int(self.repeat.get()))

    def _pending(self):
        if not self.story or self.baseline is None:
            return False
        try:
            return self.new_clip or self._part() != self.baseline
        except ValueError:
            return True

    def reset_selection(self):
        if self.selected_index >= 0:
            self._fill(self.story.parts[self.selected_index])
        else:
            self._fill(Part(0, min(self.duration, self.settings.next_length * 1000)))
        self.status.set("Selection reset. The sequence is unchanged.")

    def full_range(self):
        self.start.set(clock_time(0))
        self.end.set(clock_time(self.duration))
        self.seek(0)

    def _settle(self):
        """Resolve changes to the selection before the next operation can replace it."""
        if not self._pending():
            return True
        extending = self.new_clip or self.selected_index < 0
        prompt = ("Add this selection to the sequence?" if extending else
                  "Apply the selection changes to the current clip?")
        answer = messagebox.askyesnocancel("Unapplied selection", prompt +
                                         "\n\nChoose No to discard the selection changes, or Cancel to keep editing.",
                                         parent=self)
        if answer is None:
            return False
        if not answer:
            self.reset_selection()
            return True
        try:
            part = self._part()
            if extending:
                self.story.add(part)
                self._changed(len(self.story.parts) - 1)
            else:
                self.story.replace(self.selected_index, part)
                self._changed(self.selected_index)
        except ValueError as error:
            self.status.set(str(error))
            return False
        return True

    def _fill(self, part, new=False):
        self.start.set(clock_time(part.start))
        self.end.set(clock_time(part.end))
        self.name.set(part.name)
        self.repeat.set(str(part.repeat))
        self.baseline = part
        self.new_clip = new
        self._draft_label()
        self.seek(part.start)

    def go_to(self, value):
        try:
            self.seek(parse_time(value.get()))
            self.track.focus_set()
        except ValueError as error:
            self.status.set(str(error))

    def _mark(self, field):
        field.set(clock_time(self.position))
        self.track.focus_set()
        self.status.set("Boundary set. Choose Add clip or Update clip to include it.")

    def next_range(self):
        if not self._settle():
            return
        try:
            at = parse_time(self.end.get())
        except ValueError:
            at = self.position
        if at >= self.duration:
            self.status.set("You reached the end. Choose a new In point on the timeline.")
            return
        self._fill(Part(at, min(self.duration, at + self.settings.next_length * 1000)), new=True)
        self.track.focus_set()
        self.status.set("Next range selected. Adjust it and choose Add clip.")

    def _phone_part(self, idx):
        name, a, b = self.choices[idx]
        return Part(a, b, name.rsplit("  (", 1)[0])

    def pick_clip(self, _event):
        idx = self.clip_choice.current()
        if idx >= 0 and self._settle():
            self._fill(self._phone_part(idx), new=True)
            self.clip_choice.set("Choose a saved clip")
            self.track.focus_set()
            self.status.set("Saved clip loaded. Adjust its times or number of plays, then choose Add clip.")

    def import_all(self):
        if not self._settle():
            return
        try:
            self.story.extend(self._phone_part(i) for i in range(len(self.choices)))
            self._changed(len(self.story.parts) - 1)
        except ValueError as error:
            self.status.set(str(error))

    def _index(self):
        selected = self.view.selection()
        return int(selected[0]) if selected else -1

    def _select(self, _event):
        index = self._index()
        if index >= 0 and index != self.selected_index:
            if not self._settle():
                self.view.selection_set(str(self.selected_index))
                return
            self._highlight(index)

    def _strip(self):
        if not self.story:
            return
        self.strip.delete("all")
        total = self.story.total_ms
        x, elapsed = 0, 0
        for i, part in enumerate(self.story.parts):
            elapsed += (part.end - part.start) * part.repeat
            right = round(elapsed * self.strip.winfo_width() / total)
            fill = self.accent if i == self._index() else (INK if i % 2 == 0 else MUTED)
            self.strip.create_rectangle(x, 0, right, 20, fill=fill, outline=WHITE)
            if right - x >= 23:
                self.strip.create_text((x + right) // 2, 10, text=str(i + 1), fill=WHITE)
            x = right

    def _locate(self, event):
        total = self.story.total_ms
        if not total or not self._settle():
            return
        total = self.story.total_ms
        offset = min(total - 1, at_pixel(event.x, self.strip.winfo_width(), (0, total)))
        for i, part in enumerate(self.story.parts):
            length = part.end - part.start
            if offset < length * part.repeat:
                self._highlight(i)
                self.seek(part.start + offset % length)
                return
            offset -= length * part.repeat

    def _highlight(self, index):
        self.selected_index = index
        self.view.selection_set(str(index))
        self.view.focus(str(index))
        self.view.see(str(index))
        self._fill(self.story.parts[index])
        self._controls()
        self._strip()

    def _rebuild(self, index):
        items = self.view.get_children()
        if items:
            self.view.delete(*items)
        for i, part in enumerate(self.story.parts):
            self.view.insert("", "end", iid=str(i),
                             values=(i + 1, part.name or clock_time(part.start),
                                     clock_time(part.end - part.start), f"×{part.repeat}"))
        if self.story.parts:
            self.empty.place_forget()
            self._highlight(min(max(index, 0), len(self.story.parts) - 1))
        else:
            self.empty.place(relx=.5, rely=.54, anchor="center")
            self.selected_index = -1
            self._fill(Part(0, min(self.duration, self.settings.next_length * 1000)))
            self._controls()
            self._strip()
        self.summary.set(f"{len(self.story.parts)} clips    /    {len(self.story.ranges)} of 48 plays    /    "
                         f"{clock_time(self.story.total_ms)} total")

    def _controls(self):
        selected, count = self._index(), len(self.story.parts)
        enabled = {self.save_button: self.drafts is not None, self.update_button: selected >= 0,
                   self.undo_button: self.story.can_undo, self.redo_button: self.story.can_redo,
                   self.invert: count, self.clear: count, self.review: count, self.render_button: count}
        enabled.update({btn: selected >= 0 for btn in self.moves.values()})
        enabled[self.moves["up"]] = selected > 0
        enabled[self.moves["down"]] = 0 <= selected < count - 1
        for control, available in enabled.items():
            control.state(["!disabled" if available else "disabled"])
        self._draft_label()

    def _draft_label(self):
        if not self.story:
            return
        self.draft_state.set("Selection pending" if self._pending() else
                             "Saving unavailable" if not self.drafts else
                             "Unsaved changes" if self.story.parts != self.saved_parts else
                             "Encrypted draft saved" if self.has_saved else "New sequence")

    def _changed(self, index):
        if self.playing:
            self.stop()
        self._rebuild(index)
        self.view.focus_set()
        self.status.set("Sequence updated. Undo is available.")
        if self.settings.auto_save and self.drafts:
            self.save()

    def add(self):
        try:
            self.story.add(self._part())
            self._changed(len(self.story.parts) - 1)
        except ValueError as error:
            self.status.set(str(error))

    def update_part(self):
        try:
            index = self._index()
            self.story.replace(index, self._part())
            self._changed(index)
        except ValueError as error:
            self.status.set(str(error))

    def change(self, operation):
        if not self._settle():
            return
        idx = self._index()
        try:
            if operation in ("undo", "redo", "invert", "clear"):
                if not getattr(self.story, operation)():
                    return
                if operation == "invert":
                    idx = 0
            elif operation in ("up", "down"):
                new = idx + (1 if operation == "down" else -1)
                self.story.move(idx, new)
                idx = new
            elif operation == "split":
                self.story.split(idx, self.position)
                idx += 1
            elif operation == "duplicate":
                self.story.duplicate(idx)
                idx += 1
            elif operation == "delete":
                self.story.delete(idx)
            self._changed(idx)
        except ValueError as error:
            self.status.set(str(error))

    def _play(self, ranges):
        self.playing = True
        self.stop_button.state(["!disabled"])
        self.status.set("Opening the preview player...")
        self.session.play(ranges, self.settings.loop)

    def preview_clip(self):
        try:
            part = self._part()
            self._play(((part.start, part.end),) * part.repeat)
        except ValueError as error:
            self.status.set(str(error))

    def play_sequence(self):
        if self._settle() and self.story.ranges:
            self._play(self.story.ranges)

    def stop(self):
        self.playing = False
        self.stop_button.state(["disabled"])
        self.session.stop()

    def save(self):
        if not self._settle():
            return False
        if self.drafts is None:
            self.status.set("Draft saving is unavailable. Existing files have been left alone.")
            return False
        try:
            self.drafts.save(self.ident, self.story)
        except (ValueError, OSError):
            self.status.set("Could not save this draft. Check free space and vault folder access.")
            return False
        self.saved_parts = self.story.parts
        self.has_saved = True
        self._controls()
        self.status.set("Sequence saved. Cleanup of old versions will retry on the next save."
                        if self.drafts.cleanup_pending else "Sequence saved. Reopen this video in Clip studio to resume.")
        return True

    def backup(self):
        if self.demo or not self.archive or not self._settle():
            return
        path = filedialog.asksaveasfilename(parent=self, title="Save an encrypted version",
                                            initialfile="Sequence.vbedit", defaultextension=".vbedit",
                                            filetypes=[("VB encrypted clip draft", "*.vbedit")])
        if not path:
            return
        try:
            self.archive.backup(self.ident, self.story, path)
        except FileExistsError:
            self.status.set("That file exists. Choose a new filename to keep both versions.")
        except ValueError as error:
            self.status.set(str(error))
        except OSError:
            self.status.set("Could not save a version. Check free space and folder access.")
        else:
            self.status.set("Encrypted copy verified. Keep the same video and vault key for restore.")

    def history(self):
        if not self.archive or not self._settle():
            return
        try:
            versions = self.archive.history(self.ident, self.duration)
        except (ValueError, OSError):
            self.status.set("Could not open this video's saved versions.")
            return
        if not versions:
            self.status.set("No earlier drafts yet. Up to five previous versions are kept as you save.")
            return
        earlier = History(self, versions).result
        self.grab_set()
        if earlier:
            self._restore(earlier)

    def restore_copy(self):
        if self.demo or not self.archive or not self._settle():
            return
        path = filedialog.askopenfilename(parent=self, title="Open a version of this sequence",
                                          filetypes=[("VB encrypted clip draft", "*.vbedit")])
        if not path:
            return
        try:
            saved = self.archive.read_copy(self.ident, self.duration, path)
        except ValueError as error:
            self.status.set(str(error))
            return
        except OSError:
            self.status.set("Could not open the draft file.")
            return
        self._restore(saved)

    def _restore(self, saved):
        damaged = self.drafts is None
        prompt = f"Replace the sequence with {len(saved.parts)} clips ({clock_time(saved.total_ms)})? "
        if damaged:
            prompt += ("This saves the recovered version as the working draft now. "
                       "Any damaged file will be kept separately.")
        else:
            prompt += "You can undo this change."
        if not messagebox.askokcancel("Restore this version?", prompt, parent=self):
            return
        if damaged:
            try:
                self.archive.recover(self.ident, saved)
            except (ValueError, OSError):
                self.status.set("Could not save the recovered draft. No changes made to the open sequence.")
                return
            self.drafts = self.archive
            self.has_saved = True
            self.saved_parts = saved.parts
            self.story.restore(saved)
            self._rebuild(0)
            self.status.set("Draft recovered. Cleanup of old versions will retry on the next save."
                            if self.drafts.cleanup_pending else "Verified draft recovered. Saving is available again.")
        elif self.story.restore(saved):
            self._changed(0)
        else:
            self.status.set("This sequence already matches the selected version.")

    def render(self):
        if self.closing or self.scanning or not self._settle() or not self.story.ranges:
            return
        text = (f"Render {len(self.story.ranges)} sections ({clock_time(self.story.total_ms)}) in list order?\n\n"
                f"The vault keeps an encrypted master and a phone copy up to {self.settings.phone}p. "
                "Rendering uses temporary unencrypted workspace on this PC.")
        if self.mute.get():
            text += "\n\nBoth exports will be silent."
        if self.demo:
            text += "\n\nThis temporary project is removed when you end the demo."
        elif self.drafts:
            text += "\n\nThe current sequence will be saved as the draft for this video."
        else:
            text += ("\n\nDraft saving is unavailable. Rendering closes the editor. "
                     "If the render fails or you cancel it, any unsaved edits will be lost.")
            if self.archive:
                text += " To save your work first, cancel here and use Versions > Save encrypted copy."
        if not messagebox.askokcancel("Render sequence", text, parent=self):
            return
        if self.drafts and self.story.parts != self.saved_parts and not self.save():
            return
        labels = tuple(part.name for part in self.story.parts for _ in range(part.repeat))
        self.result = self.story.ranges, self.settings.phone, labels, self.mute.get()
        self._shutdown()

    def close(self):
        if self.scanning:
            self.scanning.stop()
            return
        if self.closing:
            return
        if not self._settle():
            return
        if self.story and self.story.parts != self.saved_parts:
            if self.drafts:
                answer = messagebox.askyesnocancel("Close Clip studio", "Save the changed sequence as an encrypted draft?",
                                                   parent=self)
                if answer is None or (answer and not self.save()):
                    return
            elif not messagebox.askokcancel("Close Clip studio", "Drafts are unavailable. Discard this sequence?",
                                            parent=self):
                return
        self._shutdown()

    def _shutdown(self):
        self.closing = True
        self._forget_tiles()
        self.session.close()
        self.body.pack_forget()
        self.cover.configure(text="Closing video...")
        self.cover.pack(fill="both", expand=True)
        self.status.set("Stopping playback and closing the video...")
        for control in (self.save_button, self.render_button, self.prefs_button):
            control.state(["disabled"])
