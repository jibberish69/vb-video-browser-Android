"""Still frames and selection playback for the desktop cut editor. No preview files."""

from decimal import Decimal, InvalidOperation
from fractions import Fraction
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
import threading
import time

from media_process import process_options, tool_path
from pcvault_jobs import ChangedSource, _id
from pcvault_playback import EncryptedVideo, media_type, playback_server


class PreviewError(ValueError):
    """A preview could not be shown. Messages never contain decoder diagnostics."""


class SceneCancelled(Exception):
    """The user stopped a scene scan or a thumbnail request."""


def _capture(args, limit, cancel, timeout):
    """Collect bounded FFmpeg output and reap the child on cancellation, including on Windows."""
    if cancel is not None and cancel.is_set():
        raise SceneCancelled
    try:
        process = subprocess.Popen(_command("ffmpeg") + args, stdout=subprocess.PIPE, **process_options())
    except OSError:
        raise PreviewError("Could not start FFmpeg. Check the installation.") from None
    # Windows does not expose subprocess pipes to select(). A bounded read on
    # a separate thread lets us also cancel when FFmpeg emits no output at all.
    output = []
    done = threading.Event()

    def read():
        try:
            output.append(process.stdout.read(limit + 1))
        except OSError:
            pass
        finally:
            done.set()

    reader = threading.Thread(target=read, name="studio-pipe", daemon=True)
    deadline = time.monotonic() + timeout
    try:
        reader.start()
        while True:
            if cancel is not None and cancel.is_set():
                raise SceneCancelled
            if time.monotonic() >= deadline:
                raise PreviewError("Video analysis timed out. Try a shorter selection.")
            if not done.wait(.05):
                continue
            if not output or len(output[0]) > limit:
                raise PreviewError("FFmpeg returned an unexpected amount of preview data.")
            try:
                status = process.wait(timeout=.05)
            except subprocess.TimeoutExpired:
                continue
            if status:
                raise PreviewError("FFmpeg could not analyze this video.")
            return output[0]
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()
        if reader.ident is not None:
            reader.join()
        process.stdout.close()


def _fit(width, height):
    return (f"scale=w='max(1,min({width},round({height}*dar)))':"
            f"h='max(1,min({height},round({width}/dar)))',"
            f"format=rgb24,setsar=1,pad={width}:{height}:(ow-iw)/2:(oh-ih)/2")


def _revision(st):
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns


class _RegisteredVideo:
    """Expose a registered revision to the same loopback reader used for vault items."""

    def __init__(self, record):
        self.path = Path(record["path"])
        # Windows can report different device/file metadata for a path
        # and its open descriptor. Compare each with its own baseline.
        self.path_revision = _revision(self.path.stat())
        with self.path.open("rb") as source:
            self.revision = _revision(os.fstat(source.fileno()))
            digest = hashlib.file_digest(source, "sha256").hexdigest()
            if not hmac.compare_digest(digest, record["sha256"]):
                raise ChangedSource
            self.check(os.fstat(source.fileno()))
            self.size = self.revision[2]
            source.seek(0)
            self.mime, self.demuxer = media_type(source.read(16))

    def check(self, st=None):
        if (_revision(self.path.stat()) != self.path_revision or
                (st is not None and _revision(st) != self.revision)):
            raise ChangedSource

    def blocks(self, start, stop):
        with self.path.open("rb") as source:
            if (_revision(os.fstat(source.fileno())) != self.revision or
                    _revision(self.path.stat()) != self.path_revision):
                raise OSError("Registered source changed")
            source.seek(start)
            while start < stop:
                block = source.read(min(256 * 1024, stop - start))
                if not block or _revision(os.fstat(source.fileno())) != self.revision:
                    raise OSError("Registered source changed")
                yield block
                start += len(block)


def _command(tool):
    exe = tool_path(tool)
    if not exe:
        raise PreviewError(f"{tool} is missing. Open Video tools to select a full FFmpeg build.")
    return [os.path.abspath(exe), "-hide_banner", "-loglevel", "error"]


def _decode(tool, args):
    try:
        result = subprocess.run(_command(tool) + args, stdout=subprocess.PIPE,
                                timeout=15, **process_options())
    except subprocess.TimeoutExpired:
        raise PreviewError("The preview decoder timed out.") from None
    except OSError:
        raise PreviewError(f"Could not start {tool}. Check the FFmpeg installation.") from None
    if result.returncode:
        raise PreviewError(f"{tool} could not decode this preview.")
    return result.stdout


class FrameSource:
    """Use on a worker thread inside a with block. stop() can also be called by the UI."""

    def __init__(self, store, jobs, source_id):
        self._store, self._jobs, self._ident = store, jobs, _id(source_id)
        self._server = self._player = self._decoder = self._video = None
        self._lock = threading.RLock()

    def __enter__(self):
        if self._server is not None:
            raise RuntimeError("The preview is already open.")
        if (self._jobs.sources / self._ident).exists():
            self._video = _RegisteredVideo(self._jobs._registered_source(self._ident))
        else:
            self._video = EncryptedVideo(self._store, self._ident)
        token = secrets.token_urlsafe(32)
        self._server = playback_server(self._video, token)
        self._worker = threading.Thread(target=self._server.serve_forever,
                                        kwargs={"poll_interval": .05}, daemon=True)
        self._worker.start()
        try:
            self._url = f"http://127.0.0.1:{self._server.server_port}/{token}"
            self._input = ["-protocol_whitelist", "http,tcp", "-f", self._video.demuxer]
            self._probe()
            return self
        except BaseException:
            self.close()
            raise

    def _probe(self):
        raw = _decode("ffprobe", ["-select_streams", "V:0", "-show_entries",
                      "format=duration:stream=duration,avg_frame_rate,r_frame_rate,index",
                      "-of", "json", *self._input, self._url])
        try:
            data = json.loads(raw)
            video = data["streams"][0]
            info = data.get("format", {})
            seconds = Decimal(info.get("duration") or video["duration"])
            if not (seconds.is_finite() and 0 < seconds <= 1 << 43):
                raise ValueError
            self.duration_ms = max(1, round(seconds * 1000))
            self._index = int(video["index"])
        except (KeyError, IndexError, TypeError, InvalidOperation, ValueError):
            raise PreviewError("No readable video with a known duration was found.") from None
        self.frame_ms = 40
        for field in ("avg_frame_rate", "r_frame_rate"):
            try:
                rate = Fraction(video[field])
                if rate > 0:
                    self.frame_ms = max(1, round(1000 / rate))
                    break
            except (KeyError, TypeError, ValueError, ZeroDivisionError):
                pass

    def _check(self):
        if self._server is None:
            raise PreviewError("The preview is closed.")
        if isinstance(self._video, _RegisteredVideo):
            self._video.check()

    def frame(self, at_ms, width, height):
        """Return the frame visible at the playhead as binary RGB PPM, including letterboxing."""
        self._check()
        if (type(at_ms) is not int or type(width) is not int or type(height) is not int or
                not 1 <= width <= 4096 or not 1 <= height <= 4096):
            raise PreviewError("Use integer milliseconds and valid preview dimensions.")
        target = max(0, min(at_ms, self.duration_ms - 1))
        # Keep preroll. Rounding timestamps up places every frame through the
        # playhead at or before output tick zero, so fps selects the last one.
        # Keep the final frame available through any audio tail. The decoder
        # emits only one frame and the subprocess has a wall clock deadline.
        return self._pictures(target, 1, "1", width, height, None)[0]

    def _pictures(self, target, count, rate, width, height, cancel):
        filters = ("tpad=stop_mode=clone:stop=-1,"
                   f"fps=fps={rate}:start_time=0:round=up:eof_action=pass," + _fit(width, height))
        args = ["-nostdin", "-filter_threads", "1", "-threads", "2",
                "-noaccurate_seek", "-ss", f"{target / 1000:.3f}", *self._input,
                "-i", self._url, "-map", f"0:{self._index}", "-an", "-sn", "-dn",
                "-vf", filters, "-frames:v", str(count), "-c:v", "rawvideo",
                "-threads:v", "1", "-f", "rawvideo", "pipe:1"]
        size = width * height * 3
        pixels = _capture(args, size * count, cancel, 15)
        self._check()
        if len(pixels) != size * count:
            raise PreviewError("No frame was available at this position.")
        header = f"P6\n{width} {height}\n255\n".encode("ascii")
        return tuple(header + pixels[i:i+size] for i in range(0, len(pixels), size))

    def filmstrip(self, start_ms, end_ms, count=8, width=96, height=54, cancel=None):
        """Sample each timeline cell at its midpoint. Return (time in ms, RGB PPM) pairs."""
        self._check()
        if (any(type(v) is not int for v in (start_ms, end_ms, count, width, height))
                or not 0 <= start_ms < end_ms <= self.duration_ms
                or not 1 <= count <= 16 or not 1 <= width <= 480 or not 1 <= height <= 270):
            raise PreviewError("Choose a valid viewport, 1 to 16 thumbnails, and sizes up to 480 by 270.")
        span = end_ms - start_ms
        points = tuple(start_ms + (2 * i + 1) * span // (2 * count) for i in range(count))
        # Decode nearby samples in one pass. For a long movie use sparse
        # seeks, so the decoder need not walk every frame to the end.
        if count <= span <= min(12000, 2000 * count):
            rate = f"{count * 1000}/{span}"
            pictures = self._pictures(points[0], count, rate, width, height, cancel)
        else:
            pictures = tuple(self._pictures(t, 1, "1", width, height, cancel)[0] for t in points)
        return tuple(zip(points, pictures))

    @property
    def playing(self):
        with self._lock:
            return self._player is not None and self._player.poll() is None

    @property
    def failed(self):
        """Detect errors and early window closure so a sequence does not restart."""
        with self._lock:
            if self._player is None:
                return False
            status = self._player.poll()
            if status is not None and time.monotonic() < self._earliest_end:
                self._early_exit = True
            return self._early_exit or status not in (None, 0) or self._decoder.poll() not in (None, 0)

    def play(self, start_ms, end_ms):
        """Preview one pass of [start, end). The studio handles repeating the list."""
        self._check()
        if type(start_ms) is not int or type(end_ms) is not int or not 0 <= start_ms < end_ms <= self.duration_ms:
            raise PreviewError("Choose a range inside this video.")
        # FFplay -ss alone can show earlier keyframes, and its -t still reads the
        # entire file. Let FFmpeg do accurate seeking and send only the selected
        # frames and samples through a local pipe. Never stage a clear movie.
        decoder = _command("ffmpeg") + [
            "-nostdin", "-ss", f"{start_ms / 1000:.3f}", *self._input, "-i", self._url,
            "-t", f"{(end_ms - start_ms) / 1000:.3f}", "-map", f"0:{self._index}", "-map", "0:a:0?",
            "-map_metadata", "-1", "-map_chapters", "-1",
            "-vf", ("scale=w='min(iw,1280)':h='min(ih,720)':"
                    "force_original_aspect_ratio=decrease:force_divisible_by=2"),
            "-fps_mode:v", "passthrough", "-enc_time_base:v", "1:1000000",
            "-c:v", "rawvideo", "-pix_fmt", "yuv420p", "-c:a", "pcm_s16le", "-f", "nut", "pipe:1"]
        player = _command("ffplay") + [
            "-autoexit", "-window_title", "VB PC Vault selection",
            "-protocol_whitelist", "pipe", "-f", "nut", "pipe:0"]
        with self._lock:
            self.stop()
            try:
                # Closing FFplay can return status 0 even on manual dismissal.
                # Stop advancing if it exits before the range could have finished.
                # Leave room for startup jitter and a short final frame. Studio's
                # own Stop control is definitive, including for very short clips.
                self._early_exit = False
                tolerance = max(250, min(750, 2 * self.frame_ms))
                self._earliest_end = time.monotonic() + (end_ms - start_ms - tolerance) / 1000
                self._decoder = subprocess.Popen(decoder, stdout=subprocess.PIPE, **process_options())
                # Only FFplay should retain the read end. Closing its window
                # releases any encoder waiting on a full pipe.
                with self._decoder.stdout as stream:
                    self._player = subprocess.Popen(player, stdout=subprocess.DEVNULL,
                                                    **process_options(stdin=stream))
            except OSError:
                self.stop()
                raise PreviewError("Could not start FFmpeg and FFplay.") from None

    def stop(self):
        """Stop both preview processes without invalidating the frame reader."""
        with self._lock:
            for process in (self._player, self._decoder):
                if process is not None and process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=1)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
            self._player = self._decoder = None

    def close(self):
        try:
            self.stop()
        finally:
            if self._server is not None:
                self._server.closing.set()
                self._server.shutdown()
                self._server.server_close()
                self._worker.join()
                self._server = self._video = self._url = None

    def __exit__(self, *exc):
        self.close()
