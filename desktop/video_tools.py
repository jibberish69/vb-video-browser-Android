"""Let the user locate an installed FFmpeg suite without changing Windows settings."""
from tkinter import filedialog, simpledialog, ttk

from media_process import TOOLS, find_suite, lookup


class ToolPicker(simpledialog.Dialog):
    def __init__(self, parent, current):
        self.current = current
        super().__init__(parent, title="Video tools")

    def body(self, frame):
        pane = ttk.Frame(frame, padding=(14, 10))
        pane.pack(fill="both", expand=True)
        ttk.Label(pane, text="Video tools on this PC", font="TkHeadingFont").pack(anchor="w")
        ttk.Label(pane, wraplength=470, text="Use a full FFmpeg build from a source you trust. "
                  "Select the extracted folder or its bin folder. Your choice lasts until you exit PC Vault."
                  ).pack(anchor="w", pady=(6, 12))
        self.rows = {}
        for name, description in zip(TOOLS, ("Editing, renders and demo", "Video details", "Playback")):
            row = ttk.Frame(pane)
            row.pack(fill="x")
            ttk.Label(row, text=name, font="TkHeadingFont", width=11).pack(side="left")
            ttk.Label(row, text=description).pack(side="left")
            self.rows[name] = ttk.Label(pane, wraplength=465)
            self.rows[name].pack(fill="x", pady=(2, 9))
        self.hint = ttk.Label(pane, wraplength=470)
        self.hint.pack(fill="x", pady=(3, 6))
        self.show_paths(self.current)
        return frame

    def show_paths(self, folder):
        for name, label in self.rows.items():
            path = lookup(name, folder)
            label.configure(text=path or "Missing",
                            foreground="#087565" if path else "#942e1b")
        self.hint.configure(text="Selected folder for this session." if folder else
                            "Using default locations. This dialog does not install software.")
        self.pending = folder

    def buttonbox(self):
        row = ttk.Frame(self, padding=(12, 0, 12, 12))
        row.pack(fill="x")
        ttk.Button(row, text="Choose folder...", command=self.pick).pack(side="left")
        ttk.Button(row, text="Use defaults", command=lambda: self.show_paths(None)).pack(side="left", padx=6)
        ttk.Button(row, text="Apply", command=self.ok, style="Action.TButton").pack(side="right")
        ttk.Button(row, text="Cancel", command=self.cancel).pack(side="right", padx=6)
        self.bind("<Escape>", self.cancel)
        self.bind("<Return>", self.ok)

    def pick(self):
        path = filedialog.askdirectory(parent=self, title="Select a trusted FFmpeg folder", mustexist=True)
        if not path:
            return
        try:
            self.show_paths(find_suite(path))
        except (OSError, ValueError):
            self.hint.configure(text="Could not find all three programs. Previous selection kept. "
                                "Choose the folder with ffmpeg, ffprobe and ffplay.")

    def apply(self):
        self.result = self.pending or ""
