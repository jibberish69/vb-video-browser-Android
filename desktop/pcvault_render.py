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

from media_process import process_options, require_tool
from pcvault_crypto import open_container, seal_container


# Only self-contained local movie demuxers may handle phone-supplied files.
# MOV external references remain disabled at FFmpeg's default (enable_drefs=0).
_INPUT_OPTIONS = ["-protocol_whitelist", "file", "-format_whitelist",
                  "mov,matroska,webm,avi,flv,mpeg,mpegts,asf,ogg"]


class RenderError(ValueError):
    """An edit could not be completed."""


class RenderCancelled(RenderError):
    """A desktop render stopped before its results were published."""


def check_cancel(cancel):
    if cancel is not None and cancel.is_set():
        raise RenderCancelled("Render canceled. No new output was saved.")


def report_progress(cancel, progress, finished, total, stage):
    check_cancel(cancel)
    if progress is not None:
        progress(finished, total, stage)
        check_cancel(cancel)


class _RenderInput:
    """Check cancellation between chunks during decryption and output staging."""

    def __init__(self, stream, cancel):
        self.stream = stream
        self.cancel = cancel

    def read(self, size=-1):
        check_cancel(self.cancel)
        return self.stream.read(size)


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


def _run(args, cancel=None):
    check_cancel(cancel)
    program = args[0]
    try:
        args = [require_tool(program), *args[1:]]
        if cancel is None:
            result = subprocess.run(args, stdout=subprocess.PIPE, check=False, **process_options())
            output = result.stdout
        else:
            # Drain stdout (including potentially large ffprobe responses) as
            # we wait. Reap the process before deleting scratch files on Windows.
            with subprocess.Popen(args, stdout=subprocess.PIPE, **process_options()) as result:
                try:
                    while True:
                        check_cancel(cancel)
                        try:
                            output, _ = result.communicate(timeout=0.1)
                            break
                        except subprocess.TimeoutExpired:
                            continue
                except BaseException:
                    result.kill()
                    result.communicate()
                    raise
            check_cancel(cancel)
    except FileNotFoundError as error:
        raise RenderError(f"{program} is missing. Select a full FFmpeg folder in Video tools, or install it on PATH.") from error
    if result.returncode:
        # FFmpeg's diagnostics can contain private paths or embedded media metadata.
        raise RenderError(f"{program} could not process this video (exit {result.returncode}).")
    return output


def _probe(source, cancel=None):
    raw = _run(["ffprobe", "-v", "error", *_INPUT_OPTIONS,
                "-show_entries", "format=duration:stream=index,codec_type,width,height,color_transfer,time_base,duration:stream_disposition=attached_pic",
                "-of", "json", str(source)], cancel)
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


def _sample_durations(duration_s):
    # With B frames disabled, the next packet is the next presentation.
    # Preserve irregular timestamps and end the last sample at Out.
    return f"setts=duration='if(eq(NEXT_PTS,NOPTS),round({duration_s}/TB)-PTS,NEXT_PTS-PTS)'"


def _encode(source, start_ms, end_ms, outputs, android_height, *, segment_info=None, cancel=None):
    video, audio, duration = segment_info or _probe(source)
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
        if segment_info:
            # Cut on the requested millisecond, not the nearest source tick.
            # Show the first retained frame right at the join so a previous
            # scene cannot linger when In lands between samples. All subsequent
            # frames keep their timestamps relative to In, even for VFR.
            time_base = Fraction(1, 1_000_000)
            vf = (f"settb=AVTB,trim=start={start}:end={end},"
                  f"setpts='if(eq(N,0),0,PTS-{(start_ms - seek) * 1000})'")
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
                "-bsf:v", _sample_durations(duration_s)]
        if audio is not None:
            af = f"atrim=start={start}:end={end},asetpts=PTS-{start}/TB"
            cmd += ["-map", f"0:{audio['index']}"]
            if segment_info:
                # Store lossless audio in intermediate files. Encoding AAC per
                # part would introduce encoder priming at each join. Keep a
                # whole number of samples per millisecond and fill source gaps.
                samples = (end_ms - start_ms) * 48
                af += (",aresample=48000:async=1:first_pts=0,"
                       f"apad=whole_len={samples},atrim=end_sample={samples}")
                cmd += ["-af", af, "-c:a", "alac"]
            else:
                cmd += ["-af", af, "-c:a", "aac", "-b:a", "128k" if mobile else "192k"]
        cmd += ["-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart", str(encoded)]
    _run(cmd, cancel)


def checked_sequence(ranges, android_height):
    """Freeze a bounded, ordered edit list before signing it or touching media."""
    if type(android_height) is not int or android_height not in (720, 1080):
        raise RenderError("Phone copy size must be 720 or 1080.")
    if not isinstance(ranges, (list, tuple)) or not 1 <= len(ranges) <= 48:
        raise RenderError("Choose 1 to 48 parts, including repeats.")
    parts = []
    length = 0
    for part in ranges:
        if not isinstance(part, (list, tuple)) or len(part) != 2:
            raise RenderError("Each part needs an in and out time.")
        start, end = part
        if type(start) is not int or type(end) is not int or not 0 <= start < end <= (1 << 53):
            raise RenderError("Each part needs integer milliseconds with 0 <= start < end.")
        length += end - start
        if length > 12 * 60 * 60 * 1000:
            raise RenderError("The finished sequence cannot exceed 12 hours.")
        parts.append((start, end))
    return tuple(parts)


def sequence_names(parts, names):
    if names is None:
        return tuple(f"Section {i + 1}" for i in range(len(parts)))
    if not isinstance(names, (list, tuple)) or len(names) != len(parts):
        raise RenderError("Supply one label per section.")
    result = []
    for i, name in enumerate(names):
        if type(name) is not str or len(name) > 240 or any(ord(c) < 32 or 0xd800 <= ord(c) <= 0xdfff for c in name):
            raise RenderError("Use single-line section labels of at most 240 characters.")
        result.append(name.strip() or f"Section {i + 1}")
    return tuple(result)


def sequence_clips(parts, names, duration):
    """Provide saved clips relative to the finished movie, never its source paths or IDs."""
    clips = []
    start = 0
    for i, ((a, b), name) in enumerate(zip(parts, names, strict=True)):
        end = duration if i == len(parts) - 1 else start + b - a
        if end <= start or end > duration:
            raise RenderError("The output is too short for its clip markers.")
        clips.append(dict(start=start, end=end, name=name, on=True))
        start = end
    return clips


def _encode_sequence(source, parts, outputs, android_height, cancel, progress, mute):
    info = _probe(source, cancel)
    if mute:
        # Explicit stream mapping omits audio in every intermediate and output.
        info = (info[0], None, info[2])
    if any(end > info[2] for _, end in parts):
        raise RenderError("All parts must fall within the source duration.")
    # One decoder at a time bounds memory even for long sequences of 4K
    # shots. Repeated ranges reuse their exact encoded samples. Intermediates
    # stay inside the same leased, private render directory as a single cut.
    unique = {}
    total = len(parts)
    for number, part in enumerate(parts, 1):
        stage = "Reusing section" if part in unique else "Rendering section"
        report_progress(cancel, progress, number - 1, total, f"{stage} {number}")
        if part in unique:
            continue
        pieces = [(path.with_name(f"part-{number}-{i}.mp4"), mobile)
                  for i, (path, mobile) in enumerate(outputs)]
        _encode(source, *part, pieces, android_height, segment_info=info, cancel=cancel)
        try:
            _, audio, _ = _probe(pieces[0][0], cancel)
        except RenderCancelled:
            raise
        except RenderError as exc:
            raise RenderError(f"Part {number} has no readable video frames. Widen the selection.") from exc
        if info[1] is not None and audio is None:
            raise RenderError(f"Part {number} has no readable audio. Adjust its boundaries.")
        unique[part] = pieces

    duration_s = f"{sum(end - start for start, end in parts) / 1000:.3f}"
    for index, (movie, mobile) in enumerate(outputs):
        report_progress(cancel, progress, total, total,
                        "Assembling phone copy" if mobile else "Assembling master")
        # Only generated basenames and validated numeric lengths enter the
        # manifest. Never open a user-supplied playlist or use '-safe 0'.
        manifest = movie.with_suffix(".ffconcat")
        with manifest.open("x", encoding="ascii", newline="\n") as file:
            file.write("ffconcat version 1.0\n")
            for part in parts:
                name = unique[part][index][0].name
                file.write(f"file {name}\nduration {(part[1] - part[0]) / 1000:.3f}\n")
        cmd = ["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-n", "-protocol_whitelist", "file",
               "-f", "concat", "-safe", "1", "-i", str(manifest), "-map", "0:v:0", "-c:v", "copy",
               "-bsf:v", _sample_durations(duration_s)]
        if info[1] is not None:
            cmd += ["-map", "0:a:0", "-c:a", "aac", "-b:a", "128k" if mobile else "192k"]
        cmd += ["-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart", str(movie)]
        _run(cmd, cancel)
    return info[1] is not None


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
    _render(source, ((start_ms, end_ms),), master, android_copy, key, android_height, allow_plaintext)


def render_sequence(source, ranges, master, *, android_copy=None, key=None,
                    android_height=720, allow_plaintext=False, names=None,
                    cancel=None, progress=None, mute=False):
    """Render ordered half-open intervals from a single original, with repeats.

    The optional progress callback receives finished sections, total sections
    (including repeats), and a stage description. Set the cancel event to stop
    before publication. A muted sequence contains no audio track on either copy.
    """
    if type(mute) is not bool:
        raise RenderError("Mute must be enabled or disabled.")
    parts = checked_sequence(ranges, android_height)
    _render(source, parts, master, android_copy, key, android_height, allow_plaintext, sequence=True,
            names=sequence_names(parts, names), cancel=cancel, progress=progress, mute=mute)


def _render(source, parts, master, android_copy, key, android_height, allow_plaintext, *,
            sequence=False, names=None, cancel=None, progress=None, mute=False):
    total = len(parts)
    report_progress(cancel, progress, 0, total, "Opening source")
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
                _, meta = open_container(key, _RenderInput(container, cancel), out)
            # A title is metadata only. It is never used to build a filesystem path.
            label = Path(str(meta.get("name") or "Video").replace("\\", "/")).stem
            source = decoded
        label = "".join(c for c in label if c.isprintable()).strip()[:160] or "Video"
        encoded = [(work / f"encoded-{i}.mp4", i != 0) for i in range(len(paths))]
        if sequence:
            expect_audio = _encode_sequence(source, parts, encoded, android_height, cancel, progress, mute)
        else:
            _encode(source, *parts[0], encoded, android_height)
        length = sum(end - start for start, end in parts)
        staged = []
        for (movie, mobile), dest in zip(encoded, paths):
            report_progress(cancel, progress, total, total,
                            "Verifying phone copy" if mobile else "Verifying master")
            v, audio, duration_ms = _probe(movie, cancel)
            if sequence:
                if expect_audio != (audio is not None):
                    raise RenderError("The audio track could not be verified. No output was saved.")
                durations = [duration_ms, float(v.get("duration", 0)) * 1000]
                if audio is not None:
                    durations.append(float(audio.get("duration", 0)) * 1000)
                if any(abs(ms - length) > 2 for ms in durations):
                    raise RenderError("Encoded duration differs from the edit. No output was saved.")
            with tempfile.NamedTemporaryFile(prefix=".vb-cut-", suffix=".pending",
                                             dir=dest.parent, delete=False) as out:
                temp = Path(out.name)
                cleanup.callback(temp.unlink, missing_ok=True)
                with movie.open("rb") as data:
                    if dest.suffix.lower() == ".vbv":
                        name = label + (" cut (phone).mp4" if mobile else " cut.mp4")
                        meta = dict(name=name, size=movie.stat().st_size, durationMs=duration_ms,
                                    width=v["width"], height=v["height"], modified=int(time.time() * 1000))
                        if sequence:
                            meta["clips"] = sequence_clips(parts, names, duration_ms)
                        seal_container(key, meta, _RenderInput(data, cancel), out)
                    else:
                        shutil.copyfileobj(_RenderInput(data, cancel), out, 1024 * 1024)
                out.flush()
                os.fsync(out.fileno())
            staged.append((temp, dest))
        report_progress(cancel, progress, total, total, "Saving output")
        published = []
        try:
            for temp, dest in staged:
                identity = temp.stat()
                check_cancel(cancel)
                _publish(temp, dest)
                published.append((dest, identity))
                check_cancel(cancel)
        except BaseException:
            for dest, identity in published:
                if dest.exists() and os.path.samestat(dest.stat(), identity):
                    dest.unlink()
            raise
