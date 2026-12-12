"""Options and confirmation dialogs for Clip studio."""
from datetime import datetime
import tkinter as tk
from tkinter import simpledialog, ttk

from clip_time import clock_time

MINIMUMS = {"0.25 s": 250, "0.5 s": 500, "1 s": 1000, "2 s": 2000, "5 s": 5000}


class ScanOptions(simpledialog.Dialog):
    def __init__(self, parent, duration, selection, prefs):
        self.duration, self.selection, self.prefs = duration, selection, prefs
        super().__init__(parent, title="Find scenes")

    def body(self, frame):
        frame.configure(padx=13, pady=8)
        ttk.Label(frame, text="Look for changes between shots", font="TkHeadingFont").pack(anchor="w", pady=(0, 5))
        self.scope = tk.StringVar(self, "whole")
        ttk.Radiobutton(frame, text="Whole video   " + clock_time(self.duration), value="whole",
                        variable=self.scope).pack(anchor="w", pady=3)
        selected = self.selection and self.selection != (0, self.duration)
        caption = "Selection only"
        if selected:
            caption += "   " + " to ".join(clock_time(t) for t in self.selection)
        ttk.Radiobutton(frame, text=caption, value="selection", variable=self.scope,
                        state="normal" if selected else "disabled").pack(anchor="w", pady=3)
        ttk.Separator(frame).pack(fill="x", pady=10)
        self.sensitivity = tk.IntVar(self, self.prefs.sensitivity)
        row = ttk.Frame(frame)
        row.pack(fill="x")
        ttk.Label(row, text="Sensitivity").pack(side="left")
        ttk.Label(row, textvariable=self.sensitivity).pack(side="right")
        tk.Scale(frame, from_=1, to=100, variable=self.sensitivity, orient="horizontal",
                 showvalue=False, highlightthickness=0, length=335).pack(fill="x")
        row = ttk.Frame(frame)
        row.pack(fill="x", pady=(0, 10))
        ttk.Label(row, text="Fewer cuts").pack(side="left")
        ttk.Label(row, text="More cuts").pack(side="right")
        row = ttk.Frame(frame)
        row.pack(fill="x")
        ttk.Label(row, text="Shortest scene").pack(side="left")
        self.minimum = ttk.Combobox(row, state="readonly", width=10, values=tuple(MINIMUMS))
        self.minimum.current(tuple(MINIMUMS.values()).index(self.prefs.minimum_ms))
        self.minimum.pack(side="right")
        ttk.Label(frame, wraplength=350, text="Review the proposed cuts before changing your sequence. "
                  "Sensitivity and minimum length are remembered for this vault.").pack(anchor="w", pady=(12, 0))
        return frame

    def buttonbox(self):
        row = ttk.Frame(self, padding=10)
        row.pack(fill="x")
        ttk.Button(row, text="Scan video", command=self.ok, style="Main.Studio.TButton").pack(side="right")
        ttk.Button(row, text="Cancel", command=self.cancel).pack(side="right", padx=8)
        self.bind("<Return>", self.ok)
        self.bind("<Escape>", self.cancel)

    def apply(self):
        start, end = self.selection if self.scope.get() == "selection" else (0, self.duration)
        self.result = start, end, self.sensitivity.get(), MINIMUMS[self.minimum.get()]


class Scanning(tk.Toplevel):
    """Grab input without blocking the editor's event loop."""
    def __init__(self, parent, cancel, start, end):
        super().__init__(parent)
        self.withdraw()
        self.transient(parent)
        self.resizable(False, False)
        self.title("Finding scenes")
        self.cancel = cancel
        self.protocol("WM_DELETE_WINDOW", self.stop)
        self.bind("<Escape>", self.stop)
        panel = ttk.Frame(self, padding=20)
        panel.pack()
        ttk.Label(panel, text="Checking " + clock_time(start) + " to " + clock_time(end),
                  font="TkHeadingFont").pack(anchor="w")
        self.bar = ttk.Progressbar(panel, length=340, mode="indeterminate")
        self.bar.pack(fill="x", pady=14)
        self.bar.start(15)
        self.action = ttk.Button(panel, text="Cancel scan", command=self.stop)
        self.action.pack(side="right")
        self.update_idletasks()
        self.geometry("+%d+%d" % (parent.winfo_rootx() + (parent.winfo_width() - self.winfo_reqwidth()) // 2,
                                   parent.winfo_rooty() + (parent.winfo_height() - self.winfo_reqheight()) // 2))
        self.deiconify()
        self.grab_set()
        self.action.focus_set()

    def stop(self, *_):
        self.cancel.set()
        self.action.configure(state="disabled", text="Stopping...")

    def finish(self):
        self.bar.stop()
        self.destroy()
        self.master.grab_set()
        self.master.focus_set()


class History(simpledialog.Dialog):
    def __init__(self, parent, versions):
        self.versions = versions
        super().__init__(parent, title="Earlier drafts")

    def body(self, frame):
        frame.configure(padx=10, pady=4)
        ttk.Label(frame, text="Choose a saved sequence to review.", font="TkHeadingFont").pack(anchor="w", pady=6)
        self.list = ttk.Treeview(frame, columns=("date", "clips", "plays", "time"), show="headings",
                                 selectmode="browse", height=5, style="Studio.Treeview")
        for key, caption, width in (("date", "Saved on this PC", 190), ("clips", "Clips", 62),
                                    ("plays", "Plays", 64), ("time", "Duration", 120)):
            self.list.heading(key, text=caption, anchor="w")
            self.list.column(key, width=width)
        self.list.pack(fill="x")
        for i, (stamp, story) in enumerate(self.versions):
            self.list.insert("", "end", iid=str(i),
                             values=(datetime.fromtimestamp(stamp).strftime("%Y-%m-%d  %H:%M:%S"),
                                     len(story.parts), len(story.ranges), clock_time(story.total_ms)))
        self.contents = tk.StringVar(self)
        ttk.Label(frame, textvariable=self.contents, wraplength=420, justify="left").pack(anchor="w", pady=10)
        self.list.bind("<<TreeviewSelect>>", self.select)
        self.list.bind("<Double-1>", self.ok)
        self.list.selection_set("0")
        self.list.focus("0")
        self.select()
        return self.list

    def select(self, *_):
        if self.list.selection():
            story = self.versions[int(self.list.selection()[0])][1]
            names = [p.name[:30] or clock_time(p.start) for p in story.parts[:4]]
            suffix = f" and {len(story.parts) - 4} more" if len(story.parts) > 4 else ""
            self.contents.set(", ".join(names) + suffix if names else "Empty sequence")

    def validate(self):
        return bool(self.list.selection())

    def apply(self):
        self.result = self.versions[int(self.list.selection()[0])][1]
