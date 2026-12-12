"""Opt-in, local scene suggestions for one range of the open studio source."""

import re

from pcvault_jobs import ChangedSource
from pcvault_preview import PreviewError, SceneCancelled, _capture

_MAX_CUTS = 47
_MAX_OUTPUT = 16 * 1024
_FRAME = re.compile(rb"frame:[0-9]+\s+pts:(-?[0-9]{1,19})\s+pts_time:\S+")
_SCORE = re.compile(rb"lavfi\.scd\.score=[0-9]+(?:\.[0-9]+)?")


def _boundaries(raw, start, end, minimum):
    lines = raw.splitlines()
    if len(lines) % 2 or len(lines) > 2 * _MAX_CUTS:
        raise PreviewError("The scene detector returned an incomplete or oversized result.")
    result = []
    previous = start
    for frame, score in zip(lines[::2], lines[1::2]):
        match = _FRAME.fullmatch(frame.strip())
        if not match or not _SCORE.fullmatch(score.strip()):
            raise PreviewError("Could not read the scene detector's timestamps.")
        # The filter time base is exactly 1/1000. Avoid the rounded pts_time field.
        at = start + int(match[1])
        if previous + minimum <= at <= end - minimum:
            result.append(at)
            previous = at
    return tuple(result)


def detect(source, start_ms, end_ms, sensitivity, minimum_ms, cancel):
    """Find up to 47 inner scene boundaries. No edits are applied or stored here."""
    if cancel.is_set():
        raise SceneCancelled
    if (any(type(v) is not int for v in (start_ms, end_ms, sensitivity, minimum_ms))
            or not 0 <= start_ms < end_ms <= source.duration_ms
            or not 1 <= sensitivity <= 100 or minimum_ms < 1):
        raise PreviewError("Choose a valid range, sensitivity from 1 to 100 and a positive minimum length.")
    span = end_ms - start_ms
    if span < 2 * minimum_ms:
        return ()
    # RGB measures colour-only cuts too. Score 11 at mid sensitivity is
    # close to FFmpeg's default. Higher sensitivity lowers the score floor.
    threshold = 1 + .004 * (100 - sensitivity) ** 2
    filters = (
        f"trim=end={span / 1000:.3f},scale=160:90:flags=area,format=rgb24,settb=1/1000,"
        f"scdet=threshold={threshold:.3f}:sc_pass=1,"
        f"select='lt(selected_n,{_MAX_CUTS})*gte(pts,{minimum_ms})*lte(pts,{span - minimum_ms})"
        f"*(isnan(prev_selected_pts)+gte(pts-prev_selected_pts,{minimum_ms}))',"
        r"metadata=mode=print:key=lavfi.scd.score:file='pipe\:1':direct=1"
    )
    try:
        source._check()
        args = ["-nostdin", "-xerror", "-filter_threads", "1", "-threads", "2",
                "-ss", f"{start_ms / 1000:.3f}", "-t", f"{span / 1000:.3f}",
                *source._input, "-i", source._url, "-map", f"0:{source._index}",
                "-an", "-sn", "-dn", "-vf", filters, "-fps_mode:v", "passthrough",
                "-frames:v", str(_MAX_CUTS), "-f", "null", "-"]
        data = _capture(args, _MAX_OUTPUT, cancel, min(600, max(30, span / 1000)))
        source._check()
    except (OSError, ChangedSource):
        raise PreviewError("The source changed or is unavailable. Reopen the video.") from None
    if cancel.is_set():
        raise SceneCancelled
    return _boundaries(data, start_ms, end_ms, minimum_ms)
