"""Shared time entry and safe selection of phone clips."""
import re


def parse_time(text):
    """Accept elapsed seconds or a clock time with up to three fractional digits."""
    fields = text.strip().split(":")
    if len(fields) > 3 or not re.fullmatch(r"[0-9]{1,12}(?:\.[0-9]{1,3})?", fields[-1]):
        raise ValueError("Enter seconds, minutes:seconds, or hours:minutes:seconds, with up to three decimal places.")
    if any(not re.fullmatch(r"[0-9]{1,12}", part) for part in fields[:-1]):
        raise ValueError("Each part of a clock time must be numeric.")
    whole, _, fraction = fields[-1].partition(".")
    parts = [int(field) for field in fields[:-1]] + [int(whole)]
    if any(part >= 60 for part in parts[1:]):
        raise ValueError("Seconds and minutes after a colon must be below 60.")
    seconds = 0
    for part in parts:
        seconds = seconds * 60 + part
    return seconds * 1000 + int(fraction.ljust(3, "0"))


def clock_time(ms):
    seconds, fraction = divmod(ms, 1000)
    minutes, seconds = divmod(seconds, 60)
    hours, minutes = divmod(minutes, 60)
    clock = f"{hours}:{minutes:02}:{seconds:02}" if hours else f"{minutes}:{seconds:02}"
    return f"{clock}.{fraction:03}"


def saved_clip_choices(metadata):
    clips = metadata.get("clips")
    if not isinstance(clips, list):
        return []
    duration = metadata.get("durationMs")
    choices = []
    for index, clip in enumerate(clips, 1):
        if not isinstance(clip, dict) or clip.get("on", True) is False:
            continue
        start, end = clip.get("start"), clip.get("end")
        if type(start) is not int or type(end) is not int or not 0 <= start < end <= (1 << 53):
            continue
        if type(duration) is int and duration > 0 and end > duration:
            continue
        title = clip.get("name")
        name = "".join(c if c.isprintable() else " " for c in title[:120]).strip() if isinstance(title, str) else ""
        name = name or f"Clip {index}"
        label = f"{name}  ({clock_time(start)} to {clock_time(end)})"
        choices.append((label, start, end))
    return choices
