#!/usr/bin/env python3
"""
Unified YouTube content downloader
Supports: individual videos, playlists, channel videos, and channel playlists
"""

import yt_dlp
import csv
import os
import sys
from youtube_transcript_api import YouTubeTranscriptApi
import click
from urllib.parse import urlparse, parse_qs
import re
import requests
import html
import json
import xml.etree.ElementTree as ET

# Handle large CSV fields
maxInt = sys.maxsize
while True:
    try:
        csv.field_size_limit(maxInt)
        break
    except OverflowError:
        maxInt = int(maxInt // 10)


def extract_video_id(url):
    """Extract video ID from various YouTube URL formats."""
    # Handle youtu.be format
    if 'youtu.be' in url:
        return url.split('/')[-1].split('?')[0]
    
    # Handle youtube.com format
    parsed = urlparse(url)
    if parsed.hostname in ('www.youtube.com', 'youtube.com'):
        if parsed.path == '/watch':
            query = parse_qs(parsed.query)
            return query.get('v', [None])[0]
        elif parsed.path.startswith('/embed/'):
            return parsed.path.split('/')[2]
        elif parsed.path.startswith('/v/'):
            return parsed.path.split('/')[2]
    
    # Fallback to regex
    patterns = [
        r'(?:v=|\/)([0-9A-Za-z_-]{11}).*',
        r'(?:embed\/)([0-9A-Za-z_-]{11})',
        r'(?:watch\?v=)([0-9A-Za-z_-]{11})'
    ]
    
    for pattern in patterns:
        match = re.search(pattern, url)
        if match:
            return match.group(1)
    
    return None


DEFAULT_LANGUAGES = ['en']


def _fetch_transcript(video_id, languages):
    """Fetch timed cues [(start, duration, text)] with youtube-transcript-api (1.x API, falling back to 0.x)."""
    api = YouTubeTranscriptApi()
    if hasattr(api, 'fetch'):
        return [(s.start, s.duration, s.text) for s in api.fetch(video_id, languages=languages)]
    return [(e['start'], e['duration'], e['text']) for e in YouTubeTranscriptApi.get_transcript(video_id, languages=languages)]


def _clean(text):
    return ' '.join((text or '').split())


def _parse_captions(content, ext):
    """Timed cues [(start, duration, text)] from a YouTube caption file (json3, srv1, srv2 or srv3)."""
    cues = []
    if ext == 'json3':
        for event in json.loads(content).get('events', []):
            text = _clean(''.join(seg.get('utf8', '') for seg in event.get('segs', [])))
            if text:
                cues.append((event.get('tStartMs', 0) / 1000, event.get('dDurationMs', 0) / 1000, text))
    else:
        root = ET.fromstring(content)
        for elem in root.iter():
            if elem.tag not in ('text', 'p'):
                continue
            text = _clean(html.unescape(''.join(elem.itertext())))
            if not text:
                continue
            if 'start' in elem.attrib:  # srv1: seconds
                start, dur = float(elem.get('start', 0)), float(elem.get('dur', 0))
            else:  # srv2/srv3: milliseconds
                start, dur = float(elem.get('t', 0)) / 1000, float(elem.get('d', 0)) / 1000
            cues.append((start, dur, text))
    return cues


def _srt_time(seconds):
    ms = int(round(max(seconds, 0) * 1000))
    h, ms = divmod(ms, 3_600_000)
    m, ms = divmod(ms, 60_000)
    s, ms = divmod(ms, 1000)
    return f"{h:02d}:{m:02d}:{s:02d},{ms:03d}"


def cues_to_srt(cues):
    """SubRip text from timed cues. A cue ends where the next begins, so rolling auto-captions don't overlap."""
    cues = [(float(start), float(dur), _clean(text)) for start, dur, text in cues if _clean(text)]
    blocks = []
    for i, (start, dur, text) in enumerate(cues):
        end = start + (dur if dur > 0 else 2)
        if i + 1 < len(cues) and start < cues[i + 1][0] < end:
            end = cues[i + 1][0]
        blocks.append(f"{i + 1}\n{_srt_time(start)} --> {_srt_time(end)}\n{text}\n")
    return '\n'.join(blocks)


def _cues_from_tracks(tracks, languages):
    """Download the first usable caption track in the preferred languages. Returns (cues, lang, ext)."""
    preferred_formats = ['json3', 'srv1', 'srv2', 'srv3']
    for lang in _caption_keys(tracks, languages):
        for track in sorted(tracks.get(lang) or [], key=lambda t: preferred_formats.index(t['ext'])
                            if t.get('ext') in preferred_formats else 999):
            if 'url' not in track or track.get('ext') not in preferred_formats:
                continue  # vtt entries are often HLS manifests
            try:
                resp = requests.get(track['url'], timeout=10)
                if resp.status_code == 200:
                    cues = _parse_captions(resp.text, track['ext'])
                    if cues:
                        return cues, lang, track['ext']
            except Exception:
                continue
    return [], None, None


def _caption_keys(available, languages):
    """Caption track keys matching the preferred languages, in order (e.g. 'en' matches 'en', 'en-GB', 'a.en')."""
    keys = []
    for lang in languages:
        for key in [lang, f'a.{lang}'] + sorted(k for k in available if k.startswith(f'{lang}-')):
            if key in available and key not in keys:
                keys.append(key)
    return keys


def get_video_info(video_url, source_type=None, source_name=None, source_url=None, languages=None):
    """Get detailed information about a video including transcript.

    languages: preferred transcript languages in order of preference (default: English).
    """
    languages = list(languages or DEFAULT_LANGUAGES)
    ydl_opts = {
        'writesubtitles': True,
        'allsubtitles': True,
        'writeautomaticsub': True,
        'subtitlesformat': 'vtt',
        'quiet': True,
        'no_warnings': True,
        'skip_download': True,
        'ignore_no_formats_error': True,  # metadata only; don't fail when no playable formats are returned
    }
    
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        try:
            info = ydl.extract_info(video_url, download=False)
            video_id = info.get('id')
            
            # Get transcript - try multiple methods
            cues = []

            # Method 1: Try youtube-transcript-api first (usually better formatting)
            try:
                cues = _fetch_transcript(video_id, languages)
                print(f"  ✓ Transcript obtained via API")
            except Exception:
                # Method 2: yt-dlp's manual subtitles, then Method 3: automatic captions
                try:
                    cues, lang, ext = _cues_from_tracks(info.get('subtitles') or {}, languages)
                    if cues:
                        print(f"  ✓ Transcript obtained via yt-dlp subtitles ({lang}, {ext})")
                    else:
                        cues, lang, ext = _cues_from_tracks(info.get('automatic_captions') or {}, languages)
                        if cues:
                            print(f"  ✓ Transcript obtained via auto-captions ({lang}, {ext})")
                    if not cues:
                        print(f"  Note: No transcript available for {video_id}")
                except Exception:
                    print(f"  Note: Could not extract transcript for {video_id}")

            transcript_text = ' '.join(_clean(text) for _, _, text in cues if _clean(text))

            result = {
                'video_id': video_id,
                'title': info.get('title', ''),
                'url': f"https://www.youtube.com/watch?v={video_id}",
                'description': info.get('description', ''),
                'transcript': transcript_text,
                'transcript_srt': cues_to_srt(cues),
                'upload_date': info.get('upload_date', ''),
                'duration': info.get('duration', 0),
                'view_count': info.get('view_count', 0),
                'channel': info.get('channel', ''),
                'channel_id': info.get('channel_id', ''),
            }
            
            # Add source information based on type
            if source_type == 'playlist':
                result['playlist_name'] = source_name
                result['playlist_url'] = source_url
            elif source_type == 'channel':
                result['channel_source_url'] = source_url
            
            return result
            
        except Exception as e:
            print(f"Error processing video {video_url}: {str(e)}")
            return None


def srt_filename(video_info):
    """'<title> [<video_id>].srt', safe on every file system."""
    title = re.sub(r'[\\/:*?"<>|\x00-\x1f]', '_', video_info.get('title') or '').strip(' .')[:80]
    return f"{title} [{video_info['video_id']}].srt" if title else f"{video_info['video_id']}.srt"


def save_video(video_info, output_file, srt_dir=None):
    """Append one video to the CSV (widening an older file's header if needed) and optionally write its .srt."""
    header, rows = [], None
    if os.path.exists(output_file) and os.path.getsize(output_file) > 0:
        with open(output_file, 'r', newline='', encoding='utf-8') as f:
            reader = csv.DictReader(f)
            header = list(reader.fieldnames or [])
            if any(key not in header for key in video_info):
                rows = list(reader)
    if not header or rows is not None:
        header += [key for key in video_info if key not in header]
        with open(output_file, 'w', newline='', encoding='utf-8') as f:
            writer = csv.DictWriter(f, fieldnames=header)
            writer.writeheader()
            writer.writerows(rows or [])
    with open(output_file, 'a', newline='', encoding='utf-8') as f:
        csv.DictWriter(f, fieldnames=header, restval='').writerow(video_info)
    if srt_dir and video_info.get('transcript_srt'):
        os.makedirs(srt_dir, exist_ok=True)
        with open(os.path.join(srt_dir, srt_filename(video_info)), 'w', encoding='utf-8') as f:
            f.write(video_info['transcript_srt'])


def process_single_video(video_url, output_file, languages=None, srt_dir=None):
    """Process a single video."""
    video_id = extract_video_id(video_url)
    if not video_id:
        print(f"Error: Could not extract video ID from {video_url}")
        return
    
    # Check if already processed
    processed_videos = set()
    if os.path.exists(output_file):
        with open(output_file, 'r', encoding='utf-8') as f:
            reader = csv.DictReader(f)
            processed_videos = set(row.get('video_id', '') for row in reader)
    
    if video_id in processed_videos:
        print(f"Video already processed: {video_id}")
        return
    
    print(f"Processing video: {video_url}")
    video_info = get_video_info(video_url, languages=languages)
    
    if video_info:
        save_video(video_info, output_file, srt_dir)
        print(f"✓ Successfully processed: {video_info['title']}")


def process_playlist(playlist_url, output_file, languages=None, srt_dir=None):
    """Process all videos in a playlist."""
    print(f"Processing playlist: {playlist_url}")
    
    ydl_opts = {
        'quiet': True,
        'no_warnings': True,
        'extract_flat': 'in_playlist',
        'ignoreerrors': True,
    }
    
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        try:
            playlist_info = ydl.extract_info(playlist_url, download=False)
            if not playlist_info.get('entries'):
                print(f"No videos found in playlist: {playlist_url}")
                return
            
            playlist_title = playlist_info.get('title', 'Unknown Playlist')
            videos = playlist_info['entries']
            print(f"Found {len(videos)} videos in playlist: {playlist_title}")
            
        except Exception as e:
            print(f"Error extracting playlist info: {str(e)}")
            return
    
    # Check for already processed videos
    processed_videos = set()
    if os.path.exists(output_file):
        with open(output_file, 'r', encoding='utf-8') as f:
            reader = csv.DictReader(f)
            processed_videos = set(row.get('video_id', '') for row in reader)
    
    # Process each video
    for i, video in enumerate(videos, 1):
        if not video:
            continue
        
        video_id = video.get('id')
        if video_id in processed_videos:
            print(f"[{i}/{len(videos)}] Skipping already processed: {video_id}")
            continue
        
        video_url = f"https://www.youtube.com/watch?v={video_id}"
        print(f"[{i}/{len(videos)}] Processing: {video.get('title', video_id)}")
        
        video_info = get_video_info(
            video_url,
            source_type='playlist',
            source_name=playlist_title,
            source_url=playlist_url,
            languages=languages
        )
        
        if video_info:
            save_video(video_info, output_file, srt_dir)
            processed_videos.add(video_id)
            print(f"  ✓ Successfully saved")


def process_channel(channel_url, output_file, mode='videos', languages=None, srt_dir=None):
    """Process all videos or all playlists from a channel."""
    if mode == 'videos':
        # Ensure we're on the videos tab
        if '/videos' not in channel_url:
            channel_url = channel_url.rstrip('/') + '/videos'
        print(f"Processing channel videos: {channel_url}")
    else:
        # Ensure we're on the playlists tab
        if '/playlists' not in channel_url:
            channel_url = channel_url.rstrip('/') + '/playlists'
        print(f"Processing channel playlists: {channel_url}")
    
    ydl_opts = {
        'quiet': True,
        'no_warnings': True,
        'extract_flat': True,
        'ignoreerrors': True,
    }
    
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        try:
            channel_info = ydl.extract_info(channel_url, download=False)
            if 'entries' not in channel_info:
                print(f"Error: Could not find content at {channel_url}")
                return
            
            entries = [e for e in channel_info['entries'] if e]
            
            if mode == 'videos':
                print(f"Found {len(entries)} videos")
                process_channel_videos(entries, channel_url, output_file, languages=languages, srt_dir=srt_dir)
            else:
                print(f"Found {len(entries)} playlists")
                for i, playlist in enumerate(entries, 1):
                    playlist_url = playlist.get('url')
                    playlist_title = playlist.get('title', 'Unknown Playlist')
                    print(f"\n[{i}/{len(entries)}] Processing playlist: {playlist_title}")
                    process_playlist(playlist_url, output_file, languages=languages, srt_dir=srt_dir)
                    
        except Exception as e:
            print(f"Error processing channel: {str(e)}")


def process_channel_videos(videos, channel_url, output_file, languages=None, srt_dir=None):
    """Process a list of video entries from a channel."""
    # Check for already processed videos
    processed_videos = set()
    if os.path.exists(output_file):
        with open(output_file, 'r', encoding='utf-8') as f:
            reader = csv.DictReader(f)
            processed_videos = set(row.get('video_id', '') for row in reader)
    
    for i, video in enumerate(videos, 1):
        video_id = video.get('id')
        if video_id in processed_videos:
            print(f"[{i}/{len(videos)}] Skipping already processed: {video_id}")
            continue
        
        video_url = f"https://www.youtube.com/watch?v={video_id}"
        print(f"[{i}/{len(videos)}] Processing: {video.get('title', video_id)}")
        
        video_info = get_video_info(
            video_url,
            source_type='channel',
            source_url=channel_url,
            languages=languages
        )
        
        if video_info:
            save_video(video_info, output_file, srt_dir)
            processed_videos.add(video_id)
            print(f"  ✓ Successfully saved")


def detect_url_type(url):
    """Detect the type of YouTube URL."""
    # First check if it's actually a YouTube URL
    if not any(domain in url for domain in ['youtube.com', 'youtu.be', 'youtube-nocookie.com']):
        return 'unknown'
    
    # Check for channel first (before checking for 'playlist' keyword)
    if '@' in url or '/channel/' in url or '/c/' in url or '/user/' in url:
        if '/playlists' in url:
            return 'channel_playlists'
        elif '/videos' in url:
            return 'channel_videos'
        else:
            # Default to videos for channel URLs without specific tab
            return 'channel_videos'
    
    # Check for video ID patterns
    if extract_video_id(url) and 'playlist' not in url:
        return 'video'
    
    # Check for playlist
    if 'playlist' in url or 'list=' in url:
        return 'playlist'
    
    return 'unknown'


@click.command()
@click.option('--url', '-u', required=True, help='YouTube URL (auto-detects type: video, playlist, channel, or channel playlists)')
@click.option('--output', '-o', default='video_info.csv', help='Output CSV file (default: video_info.csv)')
@click.option('--lang', '-l', 'languages', multiple=True, help='Preferred transcript language, repeatable in order of preference (default: en). Example: -l ar -l en')
@click.option('--srt-dir', type=click.Path(file_okay=False), help='Also save each transcript as a timed .srt subtitle file in this folder')
def main(url, output, languages, srt_dir):
    """
    Download YouTube content information and transcripts.
    
    Automatically detects and processes:
    - Individual videos
    - Playlists
    - Channel videos (/videos or channel main page)
    - Channel playlists (/playlists)
    
    Examples:
    
        yt-dlp-transcripts -u "https://www.youtube.com/watch?v=VIDEO_ID" -o video.csv
        yt-dlp-transcripts -u "https://www.youtube.com/playlist?list=PLAYLIST_ID" -o playlist.csv
        yt-dlp-transcripts -u "https://www.youtube.com/@channelname/videos" -o channel.csv
        yt-dlp-transcripts -u "https://www.youtube.com/@channelname/playlists" -o playlists.csv
    """
    
    url_type = detect_url_type(url)
    print(f"Detected URL type: {url_type}")
    kwargs = {'languages': list(languages)} if languages else {}
    if srt_dir:
        kwargs['srt_dir'] = srt_dir
    
    if url_type == 'video':
        process_single_video(url, output, **kwargs)
    elif url_type == 'playlist':
        process_playlist(url, output, **kwargs)
    elif url_type == 'channel_videos':
        process_channel(url, output, mode='videos', **kwargs)
    elif url_type == 'channel_playlists':
        process_channel(url, output, mode='playlists', **kwargs)
    else:
        print(f"Error: Could not determine URL type for: {url}")
        print("Supported URL formats:")
        print("  - Video: https://www.youtube.com/watch?v=VIDEO_ID")
        print("  - Playlist: https://www.youtube.com/playlist?list=PLAYLIST_ID")
        print("  - Channel videos: https://www.youtube.com/@channel/videos")
        print("  - Channel playlists: https://www.youtube.com/@channel/playlists")
        return
    
    print(f"\nOutput saved to: {output}")


if __name__ == "__main__":
    main()