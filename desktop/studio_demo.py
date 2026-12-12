"""A disposable practice vault. No user media, saved keys or network access."""
import io
from pathlib import Path
import secrets
import subprocess
import tempfile

from media_process import process_options, require_tool
from pcvault_crypto import seal_container
from pcvault_jobs import CutJobs
from pcvault_storage import VaultStore

# Sky, horizon, sun or moon, far hills, near hills.
_SCENES = (
    ("Desert sunrise", "b54774", "ffd284", "fff3bf", "c5674e", "602957"),
    ("Jade coast", "008ab3", "adf7dd", "fffad5", "178b85", "06485b"),
    ("Moonlit ridge", "111c52", "ac82ea", "c1f7ff", "493784", "181340"),
)


def _landscape(i, sky, horizon, sun, far, near):
    # Reuse each single-frame silhouette as the camera pans at different speeds.
    def layer(label, size, color, mask):
        return (f"color=c=0x{color}:s={size}:r=24:d=0.01,format=yuva420p,"
                f"geq=lum='lum(X,Y)':cb='cb(X,Y)':cr='cr(X,Y)':a='255*({mask})'[{label}{i}]")

    disc = "lt(hypot(X-58,Y-58),56)"
    if i == 2:
        disc += "*gt(hypot(X-80,Y-43),49)"
    y = ("125-35*t", "30+12*cos(2*t)", "70-15*t")[i]
    return [
        f"gradients=s=640x360:r=24:d=3:c0=0x{sky}:c1=0x{horizon}:"
        f"x0=0:y0=0:x1=0:y1=255:speed=0,format=yuv420p[sky{i}]",
        layer("disc", "116x116", sun, disc),
        layer("far", "800x220", far, f"gt(Y,66+33*sin(X/65+{i})+17*cos(X/23))"),
        layer("near", "960x180", near, f"gt(Y,88+45*cos(X/88-{i})+14*sin(X/34))"),
        f"[sky{i}][disc{i}]overlay=x='118+85*t':y='{y}'[sun{i}]",
        f"[sun{i}][far{i}]overlay=x='-40*t':y=140[a{i}]",
        f"[a{i}][near{i}]overlay=x='-98*t':y=180[v{i}]",
    ]


def make_demo():
    """Return (owner, store, jobs, source_id). Keep owner until the demo closes."""
    owner = tempfile.TemporaryDirectory(prefix="vb-practice-")
    try:
        root = Path(owner.name)
        video = root / "practice.mp4"
        filters, clips = [], []
        for i, (title, *colors) in enumerate(_SCENES):
            filters.extend(_landscape(i, *colors))
            clips.append(dict(name=title, start=i * 3000, end=(i + 1) * 3000, on=True))
        filters.append("[v0][v1][v2]concat=n=3:v=1:a=0[out]")
        try:
            subprocess.run([require_tool("ffmpeg"), "-nostdin", "-v", "error", "-n",
                            "-filter_complex_threads", "2", "-filter_complex", ";".join(filters),
                            "-map", "[out]", "-pix_fmt", "yuv420p", "-c:v", "libx264",
                            "-preset", "veryfast", "-threads", "2", "-g", "24",
                            "-movflags", "+faststart", str(video)],
                           check=True, timeout=30, stdout=subprocess.DEVNULL, **process_options())
        except (OSError, subprocess.SubprocessError):
            raise ValueError("The demo needs a full FFmpeg build with gradients and libx264. "
                             "Choose your FFmpeg folder in Video tools and try again.") from None
        store = VaultStore(root / "vault", secrets.token_bytes(32))
        jobs = CutJobs(store.root / "edits", store.key)
        meta = dict(name="Three horizons.mp4", size=video.stat().st_size, durationMs=9000,
                    width=640, height=360, clips=clips)
        with video.open("rb") as source, io.BytesIO() as sealed:
            seal_container(store.key, meta, source, sealed)
            length = sealed.tell()
            sealed.seek(0)
            ident = store.receive(sealed, length)
        video.unlink()
        return owner, store, jobs, ident
    except BaseException:
        owner.cleanup()
        raise
