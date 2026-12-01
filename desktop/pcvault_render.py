"""Render a precise, non-destructive cut with FFmpeg and optionally return an encrypted phone copy."""

from contextlib import ExitStack, contextmanager
from decimal import Decimal, InvalidOperation
from fractions import Fraction
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import uuid

from pcvault_crypto import open_container, seal_container


# Only self-contained local movie demuxers may handle phone-supplied files.
# MOV external references remain disabled at FFmpeg's default (enable_drefs=0).
_INPUT_OPTIONS = ["-protocol_whitelist", "file", "-format_whitelist",
                  "mov,matroska,webm,avi,flv,mpeg,mpegts,asf,ogg"]


class RenderError(ValueError):
    """An edit could not be completed."""


def _temp_root():
    if os.name == "nt":
        base = Path(os.environ.get("LOCALAPPDATA", tempfile.gettempdir()))
    else:
        base = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache")
    return base / "vb-player" / "render-temp"


def _try_lock(f):
    try:
        if os.name == "nt":
            import msvcrt
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except (BlockingIOError, PermissionError):
        return False
    except OSError as error:
        if os.name == "nt" and error.winerror in (32, 33, 36):
            return False
        raise


@contextmanager
def _lease_registry(root):
    # On Windows a second open handle can prevent deletion even after the lease
    # lock is released. Serialize lease registration and removal, never the job.
    with (root / ".leases").open("a+b") as guard:
        while not _try_lock(guard):
            time.sleep(0.025)
        yield


def _discard_marker(marker):
    try:
        marker.unlink(missing_ok=True)
    except PermissionError as error:
        if getattr(error, "winerror", None) not in (32, 33):
            raise
        # An external reader can delay deletion on Windows. The exclusive
        # registry lets the next sweep dispose of even a marker with no job.


def reap_workspaces(root):
    """Remove abandoned work inside a dedicated, application-owned private directory."""
    root = Path(root)
    with _lease_registry(root):
        for marker in root.glob("lease-*"):
            if marker.is_symlink() or not marker.is_file():
                continue
            job = root / ("job-" + marker.name[6:])
            try:
                with marker.open("r+b") as lease:
                    if not _try_lock(lease):
                        continue
                    if job.is_symlink():
                        continue
                    if job.is_dir():
                        shutil.rmtree(job)
                _discard_marker(marker)
            except (FileNotFoundError, PermissionError):
                # A terminating Windows encoder can briefly keep a staging file open.
                continue


@contextmanager
def private_workspace(root=None):
    """Reserve a private job directory, cleaning up on exit and recovering prior jobs."""
    root = _temp_root() if root is None else Path(root)
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    reap_workspaces(root)
    job = uuid.uuid4().hex
    marker = root / ("lease-" + job)
    work = root / ("job-" + job)
    with _lease_registry(root):
        lease = marker.open("x+b")
        try:
            if not _try_lock(lease):
                raise RenderError("Could not reserve a private render workspace.")
            work.mkdir(mode=0o700)
        except BaseException:
            lease.close()
            _discard_marker(marker)
            raise
    try:
        yield work
    finally:
        with _lease_registry(root):
            try:
                shutil.rmtree(work)
            finally:
                lease.close()
                if not work.exists():
                    _discard_marker(marker)


def _run(args):
    try:
        result = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, check=False)
    except FileNotFoundError as error:
        raise RenderError(f"{args[0]} must be installed and on PATH.") from error
    if result.returncode:
        # FFmpeg's diagnostics can contain private paths or embedded media metadata.
        raise RenderError(f"{args[0]} could not process this video (exit {result.returncode}).")
    return result.stdout


def _probe(source):
    raw = _run(["ffprobe", "-v", "error", *_INPUT_OPTIONS,
                "-show_entries", "format=duration:stream=index,codec_type,width,height,color_transfer,time_base,duration:stream_disposition=attached_pic",
                "-of", "json", str(source)])
    data = json.loads(raw)
    streams = data.get("streams", [])
    video = next((s for s in streams if s.get("codec_type") == "video"
                  and not s.get("disposition", {}).get("attached_pic")), None)
    if not video or not video.get("width") or not video.get("height"):
        raise RenderError("The input contains no readable video track.")
    audio = next((s for s in streams if s.get("codec_type") == "audio"), None)
    try:
        duration = Decimal(data.get("format", {}).get("duration") or video.get("duration") or "0")
    except InvalidOperation as error:
        raise RenderError("Could not read the video duration.") from error
    if not duration.is_finite() or duration <= 0:
        raise RenderError("Could not read the video duration.")
    return video, audio, int((duration * 1000).to_integral_value())


def _encode(source, start_ms, end_ms, outputs, android_height):
    video, audio, duration = _probe(source)
    if start_ms >= duration or end_ms > duration + 1:
        raise RenderError("The cut must be within the source duration.")
    if video.get("color_transfer") in ("smpte2084", "arib-std-b67"):
        raise RenderError("This export currently supports SDR video. HDR needs tone mapping.")
    # Recent FFmpeg rejects the old -1 encoder-time-base alias. An explicit
    # positive stream time base keeps irregular source timestamps on all versions.
    try:
        time_base = Fraction(video["time_base"])
    except (KeyError, ValueError, ZeroDivisionError) as error:
        raise RenderError("Could not read the video time base.") from error
    if time_base <= 0:
        raise RenderError("Could not read the video time base.")
    # FFmpeg's accurate input seek decodes from a prior keyframe. Keeping a brief
    # preroll and trimming by timestamp also handles starts between actual frames.
    seek = max(0, start_ms - 2000)
    start = f"{(start_ms - seek) / 1000:.3f}"
    end = f"{(end_ms - seek) / 1000:.3f}"
    duration_s = f"{(end_ms - start_ms) / 1000:.3f}"
    cmd = ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-n",
           *_INPUT_OPTIONS]
    if seek:
        cmd += ["-ss", f"{seek / 1000:.3f}"]
    cmd += ["-i", str(source)]
    for encoded, mobile in outputs:
        vf = f"trim=start={start}:end={end},setpts=PTS-{start}/TB"
        if mobile:
            # Fit 720x1280 or 1080x1920 including portrait, without enlarging.
            long_side = android_height * 16 // 9
            w = f"if(gte(iw,ih),{long_side},{android_height})"
            h = f"if(gte(iw,ih),{android_height},{long_side})"
            vf += (f",scale=w='min(iw,{w})':h='min(ih,{h})'"
                   ":force_original_aspect_ratio=decrease:force_divisible_by=2")
        else:
            vf += ",pad=ceil(iw/2)*2:ceil(ih/2)*2"
        cmd += ["-map", f"0:{video['index']}", "-vf", vf,
                "-c:v", "libx264", "-crf", "23" if mobile else "17", "-preset", "fast",
                "-pix_fmt", "yuv420p", "-bf", "0", "-fps_mode:v", "passthrough",
                "-enc_time_base:v", f"{time_base.numerator}:{time_base.denominator}",
                # With B frames disabled the next packet is the next presentation.
                # Describe each sample's true duration and end the last sample at Out.
                "-bsf:v", f"setts=duration='if(eq(NEXT_PTS,NOPTS),round({duration_s}/TB)-PTS,NEXT_PTS-PTS)'"]
        if audio is not None:
            cmd += ["-map", f"0:{audio['index']}", "-af", f"atrim=start={start}:end={end},asetpts=PTS-{start}/TB",
                    "-c:a", "aac", "-b:a", "128k" if mobile else "192k"]
        cmd += ["-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart", str(encoded)]
    _run(cmd)


def _publish(staged, destination):
    # Windows rename rejects existing names. POSIX rename would replace them.
    if os.name == "nt":
        os.rename(staged, destination)
    else:
        os.link(staged, destination)


def render_cut(source, start_ms, end_ms, master, *, android_copy=None, key=None,
               android_height=720, allow_plaintext=False):
    """Render [start_ms, end_ms) to fresh .mp4 or .vbv destinations.

    Source can be a local video or a .vbv. An encrypted source can leave its vault
    as a normal MP4 only with allow_plaintext=True. Parents must already exist.
    A phone copy fits within the requested 720p or 1080p dimensions.
    """
    if type(start_ms) is not int or type(end_ms) is not int or not (0 <= start_ms < end_ms):
        raise RenderError("Supply integer milliseconds with 0 <= start < end.")
    if android_height not in (720, 1080):
        raise RenderError("Phone copy size must be 720 or 1080.")
    source = Path(source).resolve(strict=True)
    if not source.is_file():
        raise RenderError("Select a source video file.")
    paths = [Path(master).absolute()]
    if android_copy is not None:
        paths.append(Path(android_copy).absolute())
    if any(p.suffix.lower() not in (".mp4", ".vbv") for p in paths):
        raise RenderError("Use .mp4 for a normal output or .vbv for a vault output.")
    if len({p.resolve() for p in paths}) != len(paths):
        raise RenderError("Choose distinct output paths.")
    for p in paths:
        if os.path.lexists(p):
            raise FileExistsError(f"Output already exists: {p.name}")
        if not p.parent.is_dir():
            raise RenderError("Create the output directory before rendering.")
    private = source.suffix.lower() == ".vbv"
    if private and not allow_plaintext and any(p.suffix.lower() != ".vbv" for p in paths):
        raise RenderError("A private cut requires vault outputs unless explicitly exported as plaintext.")
    if (private or any(p.suffix.lower() == ".vbv" for p in paths)) and (key is None or len(key) != 32):
        raise RenderError("This operation needs the 32-byte vault key.")

    with private_workspace() as work, ExitStack() as cleanup:
        label = source.stem
        if private:
            decoded = work / "input.media"
            with source.open("rb") as container, decoded.open("xb") as out:
                _, meta = open_container(key, container, out)
            # A title is metadata only. It is never used to build a filesystem path.
            label = Path(str(meta.get("name") or "Video").replace("\\", "/")).stem
            source = decoded
        label = "".join(c for c in label if c.isprintable()).strip()[:160] or "Video"
        encoded = [(work / f"encoded-{i}.mp4", i != 0) for i in range(len(paths))]
        _encode(source, start_ms, end_ms, encoded, android_height)
        staged = []
        for (movie, mobile), dest in zip(encoded, paths):
            v, _, duration_ms = _probe(movie)
            with tempfile.NamedTemporaryFile(prefix=".vb-cut-", suffix=".pending",
                                             dir=dest.parent, delete=False) as out:
                temp = Path(out.name)
                cleanup.callback(temp.unlink, missing_ok=True)
                with movie.open("rb") as data:
                    if dest.suffix.lower() == ".vbv":
                        name = label + (" cut (phone).mp4" if mobile else " cut.mp4")
                        meta = dict(name=name, size=movie.stat().st_size, durationMs=duration_ms,
                                    width=v["width"], height=v["height"], modified=int(time.time() * 1000))
                        seal_container(key, meta, data, out)
                    else:
                        shutil.copyfileobj(data, out, 1024 * 1024)
                out.flush()
                os.fsync(out.fileno())
            staged.append((temp, dest))
        published = []
        try:
            for temp, dest in staged:
                identity = temp.stat()
                _publish(temp, dest)
                published.append((dest, identity))
        except BaseException:
            for dest, identity in published:
                if dest.exists() and os.path.samestat(dest.stat(), identity):
                    dest.unlink()
            raise
