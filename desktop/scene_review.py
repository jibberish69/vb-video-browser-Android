"""Review scene suggestions without mutating the open sequence."""
from dataclasses import dataclass
from tkinter import simpledialog, ttk

from clip_time import clock_time
from pcvault_story import MAX_RANGES, MAX_TOTAL_MS, Part


def scene_parts(start_ms, end_ms, boundaries):
    """Use absolute source times, including both edges of the scan window."""
    edges = (start_ms, *boundaries, end_ms)
    if any(type(ms) is not int or ms < 0 for ms in edges) or any(
            a >= b for a, b in zip(edges, edges[1:])):
        raise ValueError("Scene times must increase from In to Out.")
    return tuple(Part(a, b, f"Scene {i}") for i, (a, b) in enumerate(zip(edges, edges[1:]), 1))


@dataclass(frozen=True)
class Selection:
    parts: tuple[Part, ...]
    duration: int
    append: bool
    replace: bool
    hint: str


def selection(scenes, chosen, existing_count):
    """Retain source order and original scene numbers regardless of click order."""
    if type(existing_count) is not int or not 0 <= existing_count <= MAX_RANGES:
        raise ValueError("Invalid number of plays in the current sequence.")
    indices = set(chosen)
    parts = tuple(p for i, p in enumerate(scenes) if i in indices)
    count = len(parts)
    duration = sum(p.end - p.start for p in parts)
    room = MAX_RANGES - existing_count
    append = replace = False
    if not count:
        hint = "Select at least one scene to continue."
    elif count > MAX_RANGES:
        hint = f"Select up to {MAX_RANGES} scenes for one sequence."
    elif duration > MAX_TOTAL_MS:
        hint = "Select scenes totaling 12 hours or less."
    elif count > room:
        replace = True
        hint = (f"Room for {room} more. Select fewer scenes to append, or replace the sequence."
                if room else "The sequence is full. You can still replace it with these scenes.")
    else:
        append = replace = True
        hint = (f"Appending will use {existing_count + count} of {MAX_RANGES} plays."
                if existing_count else "The selected scenes will appear in source order.")
    return Selection(parts, duration, append, replace, hint)


class ReviewScenes(simpledialog.Dialog):
    """A modal picker. The caller owns the actual edits and their undo history."""

    def __init__(self, parent, start_ms, end_ms, boundaries, existing_count):
        self.scenes = scene_parts(start_ms, end_ms, boundaries)
        self.existing_count = existing_count
        prior = parent.grab_current()
        try:
            super().__init__(parent, title="Review scenes")
        finally:
            if prior is not None and prior.winfo_exists() and parent.grab_current() is None:
                prior.grab_set()

    def body(self, frame):
        self.frame = frame
        pane = ttk.Frame(frame, style="Studio.TFrame", padding=12)
        pane.pack(fill="both", expand=True)
        top = ttk.Frame(pane, style="Studio.TFrame")
        top.pack(fill="x")
        ttk.Label(top, text="Choose scenes", style="Head.Studio.TLabel").pack(side="left")
        for text, action in (("Invert", self._invert), ("None", self._none), ("All", self._all)):
            ttk.Button(top, text=text, command=action, style="Studio.TButton", width=-1).pack(side="right", padx=2)
        ttk.Label(pane, text="Click to toggle a scene. Shift-click to select a range.",
                  style="Studio.TLabel").pack(anchor="w", pady=(5, 9))
        if len(self.scenes) == MAX_RANGES:
            ttk.Label(pane, wraplength=515, style="Studio.TLabel",
                      text="Scene limit reached. The last section may contain more cuts. "
                           "Scan a smaller selection to review them.").pack(anchor="w", pady=(0, 9))
        table = ttk.Frame(pane, style="Studio.TFrame")
        table.pack(fill="both", expand=True)
        rows = min(10, max(3, (self.winfo_screenheight() - 360) // 32), max(3, len(self.scenes)))
        self.view = ttk.Treeview(table, show="headings", selectmode="extended", style="Studio.Treeview",
                                 height=rows, columns=("name", "start", "end", "length"))
        for col, header in (("name", "Scene"), ("start", "Source in"), ("end", "Source out"), ("length", "Length")):
            anchor = "w" if col == "name" else "center"
            self.view.heading(col, text=header, anchor=anchor)
            self.view.column(col, width=115 if col == "name" else 135, anchor=anchor)
        scroll = ttk.Scrollbar(table, command=self.view.yview)
        self.view.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right", fill="y")
        self.view.pack(side="left", fill="both", expand=True)
        for i, part in enumerate(self.scenes):
            self.view.insert("", "end", iid=str(i), values=(
                part.name, clock_time(part.start), clock_time(part.end), clock_time(part.end - part.start)))
        self.view.focus("0")
        self.view.bind("<Button-1>", self._click)
        self.view.bind("<Control-a>", self._all)
        self.view.bind("<<TreeviewSelect>>", self._refresh)
        self.summary = ttk.Label(pane, style="Head.Studio.TLabel")
        self.summary.pack(anchor="w", pady=(10, 2))
        self.hint = ttk.Label(pane, style="Studio.TLabel", wraplength=525)
        self.hint.pack(anchor="w")
        return self.view

    def buttonbox(self):
        self.frame.pack_configure(fill="both", expand=True)
        actions = ttk.Frame(self, padding=(5, 3, 5, 8))
        actions.pack(side="bottom", fill="x")
        ttk.Button(actions, text="Cancel", style="Studio.TButton", command=self.cancel).pack(side="left")
        self.append = ttk.Button(actions, text="Append selected" if self.existing_count else "Add selected",
                                 style="Main.Studio.TButton", command=lambda: self._finish("append"))
        self.append.pack(side="right")
        self.replace = ttk.Button(actions, text="Replace sequence", style="Studio.TButton",
                                  command=lambda: self._finish("replace"))
        if self.existing_count:
            self.replace.pack(side="right", padx=6)
        self.bind("<Escape>", self.cancel)
        self.view.bind("<Return>", lambda _: self.append.invoke())
        self._all()
        self._refresh()
        self.minsize(490, 325)

    def _click(self, event):
        row = self.view.identify_row(event.y)
        if row and self.view.identify_region(event.x, event.y) == "cell" and not event.state & 1:
            self.view.focus_set()
            self.view.focus(row)
            self.view.selection_toggle(row)
            return "break"

    def _none(self):
        self.view.selection_remove(self.view.selection())

    def _all(self, _event=None):
        self.view.selection_set(self.view.get_children())
        return "break"

    def _invert(self):
        self.view.selection_toggle(self.view.get_children())

    def _selected(self):
        return selection(self.scenes, map(int, self.view.selection()), self.existing_count)

    def _refresh(self, _event=None):
        state = self._selected()
        self.summary.configure(text=f"{len(state.parts)} of {len(self.scenes)} selected   ·   {clock_time(state.duration)}")
        self.hint.configure(text=state.hint)
        self.append.state(["!disabled" if state.append else "disabled"])
        self.replace.state(["!disabled" if state.replace else "disabled"])

    def _finish(self, mode):
        state = self._selected()
        if (mode == "append" and state.append) or (mode == "replace" and state.replace):
            self.result = mode, state.parts
            self.cancel()
