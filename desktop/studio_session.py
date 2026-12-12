"""Local edit preferences and the single owner of the decoder for one studio window."""

from dataclasses import asdict, dataclass, fields
import json
from pathlib import Path
import queue
from threading import Event, Thread

from pcvault_jobs import ChangedSource, _atomic_file
from pcvault_preview import FrameSource, PreviewError
from pcvault_story import Drafts
from studio_scenes import detect, SceneCancelled


@dataclass(frozen=True)
class Preferences:
    jump: int = 5
    phone: int = 720
    next_length: int = 10
    loop: bool = False
    auto_save: bool = False
    accent: str = "Teal"
    sensitivity: int = 65
    minimum_ms: int = 500
    filmstrip: bool = False

    def __post_init__(self):
        for value, choices in ((self.jump, JUMPS), (self.phone, HEIGHTS),
                               (self.next_length, LENGTHS), (self.accent, ACCENTS)):
            if type(value) is not type(next(iter(choices))) or value not in choices:
                raise ValueError("Select a supported editing preference.")
        if type(self.minimum_ms) is not int or self.minimum_ms not in (250, 500, 1000, 2000, 5000):
            raise ValueError("Choose a supported minimum scene length.")
        if type(self.sensitivity) is not int or not 1 <= self.sensitivity <= 100:
            raise ValueError("Use a scene sensitivity between 1 and 100.")
        if any(type(flag) is not bool for flag in (self.loop, self.auto_save, self.filmstrip)):
            raise ValueError("Select valid playback and draft options.")

    @staticmethod
    def file(root):
        return Path(root) / "studio-settings.json"

    @classmethod
    def load(cls, root):
        try:
            with cls.file(root).open("rb") as stream:
                data = json.loads(stream.read(2049))
            if not isinstance(data, dict):
                return cls()
            return cls(**{field.name: data.get(field.name, field.default) for field in fields(cls)})
        except (OSError, TypeError, ValueError, KeyError, RecursionError):
            return cls()

    def save(self, root):
        # No asset IDs, vault identifiers, names, keys or edit times in this file.
        _atomic_file(self.file(root), json.dumps(asdict(self)).encode("ascii"))


JUMPS = (1, 2, 5, 10, 15, 30, 60)
HEIGHTS = (720, 1080)
LENGTHS = (3, 5, 10, 15, 30, 60, 120)
ACCENTS = {"Teal": "#087565", "Blue": "#235bbc", "Plum": "#84408a"}
ZOOMS = {"Fit": 0, "5 sec": 5, "15 sec": 15, "1 min": 60, "5 min": 300}


def viewport(duration, position, zoom):
    span = min(duration, ZOOMS[zoom] * 1000 or duration)
    left = min(duration - span, max(0, position - span // 2))
    return left, left + span


def at_pixel(x, width, bounds):
    left, right = bounds
    return left + round((right - left) * min(1, max(0, x / max(width, 1))))


def _failure(error):
    if isinstance(error, ChangedSource):
        return "This PC video changed. Register it again to edit the new version."
    if isinstance(error, PreviewError):
        return str(error)
    if isinstance(error, FileNotFoundError):
        return "The video or a media tool is missing. Check the source, FFmpeg and FFprobe."
    return "Could not read this source. Check the video and the installed media tools."


class Session:
    """Use one decoder off the GUI thread. New seeks replace pending requests."""

    def __init__(self, store, jobs, ident):
        self.events = queue.SimpleQueue()
        self.commands = queue.SimpleQueue()
        self.frames = queue.Queue(maxsize=1)
        self.tools = queue.SimpleQueue()
        self.thumbnail_cancel = Event()
        self.scan_cancel = Event()
        self.halt = Event()
        self.wake = Event()
        self.control = Event()
        self.thread = Thread(target=self._run, args=(store, jobs, ident),
                             name="studio-decoder", daemon=False)
        self.thread.start()

    def cancel_thumbnails(self):
        self.thumbnail_cancel.set()

    def filmstrip(self, key, start, end, count, width, height):
        self.cancel_thumbnails()
        self.thumbnail_cancel = Event()
        self.tools.put(("thumbnails", key, self.thumbnail_cancel, (start, end, count, width, height)))
        self.wake.set()

    def scan(self, start, end, sensitivity, minimum):
        self.cancel_thumbnails()
        self.scan_cancel = Event()
        self.tools.put(("scenes", (start, end), self.scan_cancel, (start, end, sensitivity, minimum)))
        self.wake.set()
        return self.scan_cancel

    def _tool(self, source):
        kind, key, cancel, args = self.tools.get()
        try:
            if cancel.is_set():
                raise SceneCancelled()
            if kind == "scenes":
                data = detect(source, *args, cancel=cancel)
            else:
                data = source.filmstrip(*args, cancel=cancel)
        except SceneCancelled:
            self.events.put((kind, key, None, "Scan canceled." if kind == "scenes" else ""))
        except Exception as error:
            self.events.put((kind, key, None, _failure(error)))
        else:
            self.events.put((kind, key, data, ""))

    def play(self, ranges, loop):
        self.commands.put((ranges, loop))
        self.control.set()

    def stop(self):
        self.play((), False)

    def close(self):
        self.halt.set()
        self.cancel_thumbnails()
        self.scan_cancel.set()
        self.control.set()
        self.wake.set()

    def seek(self, ticket, ms, width, height):
        try:
            self.frames.get_nowait()
        except queue.Empty:
            pass
        self.frames.put_nowait((ticket, ms, width, height))
        self.wake.set()

    def _run(self, store, jobs, ident):
        try:
            with FrameSource(store, jobs, ident) as source:
                drafts, story, warning = None, None, ""
                try:
                    drafts = Drafts(store.root, store.key)
                    story = drafts.load(ident, source.duration_ms)
                except (ValueError, OSError):
                    # Never let an automatically created empty project overwrite a bad draft.
                    warning = ("The saved draft could not be opened. Use Versions to recover a verified copy."
                               if drafts else "The draft folder could not be opened. Saving is disabled.")
                self.events.put(("ready", source.duration_ms, source.frame_ms, drafts, story, warning))
                # A sparse thumbnail pass can take many seconds. Playback,
                # in particular Stop, must never wait for those seeks.
                player = Thread(target=self._playback, args=(source,), name="studio-preview")
                player.start()
                try:
                    self._serve(source)
                finally:
                    self.close()
                    player.join()
        except Exception as error:
            self.events.put(("failure", _failure(error)))
        finally:
            self.events.put(("closed",))

    def _playback(self, source):
        ranges, loop, index = (), False, 0
        while not self.halt.is_set():
            self.control.clear()
            if self.halt.is_set():
                break
            request = None
            while not self.commands.empty():
                request = self.commands.get()
            if request is not None:
                source.stop()
                ranges, loop = request
                index = 0
                if not ranges:
                    self.events.put(("stopped", "Preview stopped."))
            if ranges and not source.playing:
                if index and source.failed:
                    ranges = ()
                    self.events.put(("stopped", "Preview closed early or could not play this section."))
                elif index == len(ranges):
                    if loop:
                        index = 0
                    else:
                        ranges = ()
                        self.events.put(("stopped", "Preview finished."))
                if ranges and not self.halt.is_set():
                    try:
                        source.play(*ranges[index])
                        self.events.put(("playing", index + 1, len(ranges)))
                        index += 1
                    except Exception as error:
                        ranges = ()
                        self.events.put(("stopped", _failure(error)))
            self.control.wait(.08 if ranges else None)

    def _serve(self, source):
        while not self.halt.is_set():
            self.wake.clear()
            if self.halt.is_set():
                break
            try:
                ticket, ms, width, height = self.frames.get_nowait()
            except queue.Empty:
                if not self.tools.empty():
                    self._tool(source)
                    continue
                self.wake.wait()
                continue
            try:
                self.events.put(("frame", ticket, source.frame(ms, width, height)))
            except Exception as error:
                self.events.put(("frame_error", ticket, _failure(error)))
