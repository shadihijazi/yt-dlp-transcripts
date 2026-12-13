"""Thin bridge between the Android app and yt_dlp_transcripts.core.

The core functions are used unchanged; this module only redirects their
progress output to the app and adds a stop button.
"""
import io
import sys
import threading

from yt_dlp_transcripts import core


class Cancelled(BaseException):
    """BaseException so the core's `except Exception` blocks don't swallow it."""


_cancel = threading.Event()
_get_video_info = core.get_video_info


def _guarded_get_video_info(*args, **kwargs):
    if _cancel.is_set():
        raise Cancelled()
    return _get_video_info(*args, **kwargs)


core.get_video_info = _guarded_get_video_info


class _LineWriter(io.TextIOBase):
    def __init__(self, listener):
        self._listener = listener
        self._buffer = ""

    def write(self, text):
        self._buffer += text
        while "\n" in self._buffer:
            line, self._buffer = self._buffer.split("\n", 1)
            if line.strip():
                self._listener.onLine(line)
        return len(text)


def cancel():
    _cancel.set()


def run(url, output_file, languages, listener):
    """Process any supported YouTube URL into output_file. Returns 'done', 'cancelled' or 'unknown'."""
    _cancel.clear()
    langs = [code.strip() for code in languages.split(",") if code.strip()] or None
    url_type = core.detect_url_type(url)
    saved_stdout = sys.stdout
    sys.stdout = _LineWriter(listener)
    try:
        print(f"Detected URL type: {url_type}")
        if url_type == "video":
            core.process_single_video(url, output_file, languages=langs)
        elif url_type == "playlist":
            core.process_playlist(url, output_file, languages=langs)
        elif url_type == "channel_videos":
            core.process_channel(url, output_file, mode="videos", languages=langs)
        elif url_type == "channel_playlists":
            core.process_channel(url, output_file, mode="playlists", languages=langs)
        else:
            return "unknown"
        return "done"
    except Cancelled:
        return "cancelled"
    finally:
        sys.stdout.write("\n")
        sys.stdout = saved_stdout
