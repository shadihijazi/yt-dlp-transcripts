#!/usr/bin/env python3
"""
Test suite for yt_dlp_transcripts core functionality
"""

import pytest
import tempfile
import csv
import os
from unittest.mock import patch, MagicMock
from click.testing import CliRunner

from yt_dlp_transcripts.core import (
    extract_video_id,
    detect_url_type,
    get_video_info,
    process_single_video,
    main
)


class TestExtractVideoId:
    """Test video ID extraction from various URL formats"""
    
    def test_standard_watch_url(self):
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assert extract_video_id(url) == "dQw4w9WgXcQ"
    
    def test_short_url(self):
        url = "https://youtu.be/dQw4w9WgXcQ"
        assert extract_video_id(url) == "dQw4w9WgXcQ"
    
    def test_embed_url(self):
        url = "https://www.youtube.com/embed/dQw4w9WgXcQ"
        assert extract_video_id(url) == "dQw4w9WgXcQ"
    
    def test_watch_url_with_params(self):
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLrAXt&index=1"
        assert extract_video_id(url) == "dQw4w9WgXcQ"
    
    def test_mobile_url(self):
        url = "https://m.youtube.com/watch?v=dQw4w9WgXcQ"
        assert extract_video_id(url) == "dQw4w9WgXcQ"
    
    def test_invalid_url(self):
        url = "https://www.youtube.com/playlist?list=PLrAXt"
        assert extract_video_id(url) is None


class TestDetectUrlType:
    """Test URL type detection"""
    
    def test_video_url(self):
        assert detect_url_type("https://www.youtube.com/watch?v=VIDEO_ID") == "video"
        assert detect_url_type("https://youtu.be/VIDEO_ID") == "video"
    
    def test_playlist_url(self):
        assert detect_url_type("https://www.youtube.com/playlist?list=PLAYLIST_ID") == "playlist"
        # Note: watch URLs with list parameter are detected as videos (video takes precedence)
        assert detect_url_type("https://www.youtube.com/watch?v=VIDEO&list=PLAYLIST") == "video"
    
    def test_channel_videos_url(self):
        assert detect_url_type("https://www.youtube.com/@channel/videos") == "channel_videos"
        assert detect_url_type("https://www.youtube.com/c/channel/videos") == "channel_videos"
    
    def test_channel_playlists_url(self):
        # Should properly detect channel playlists URLs
        assert detect_url_type("https://www.youtube.com/@channel/playlists") == "channel_playlists"
    
    def test_channel_default_url(self):
        # Channel without specific tab defaults to videos
        assert detect_url_type("https://www.youtube.com/@channel") == "channel_videos"
    
    def test_unknown_url(self):
        assert detect_url_type("https://example.com") == "unknown"


class TestGetVideoInfo:
    """Test video information extraction"""
    
    @patch('yt_dlp_transcripts.core.yt_dlp.YoutubeDL')
    @patch('yt_dlp_transcripts.core.YouTubeTranscriptApi')
    def test_get_video_info_success(self, mock_transcript_api, mock_yt_dlp):
        # Mock yt-dlp response
        mock_ydl_instance = MagicMock()
        mock_yt_dlp.return_value.__enter__.return_value = mock_ydl_instance
        mock_ydl_instance.extract_info.return_value = {
            'id': 'test_id',
            'title': 'Test Video',
            'description': 'Test Description',
            'upload_date': '20240101',
            'duration': 300,
            'view_count': 1000,
            'channel': 'Test Channel',
            'channel_id': 'channel_123'
        }
        
        # Mock transcript API
        mock_transcript_api.return_value.fetch.return_value = [
            MagicMock(text='Hello', start=0.0, duration=1.5), MagicMock(text='World', start=1.5, duration=2.0)
        ]
        
        result = get_video_info("https://www.youtube.com/watch?v=test_id")
        
        assert result['video_id'] == 'test_id'
        assert result['title'] == 'Test Video'
        assert result['transcript'] == 'Hello World'
        assert result['duration'] == 300
    
    @patch('yt_dlp_transcripts.core.yt_dlp.YoutubeDL')
    def test_get_video_info_no_transcript(self, mock_yt_dlp):
        # Mock yt-dlp response
        mock_ydl_instance = MagicMock()
        mock_yt_dlp.return_value.__enter__.return_value = mock_ydl_instance
        mock_ydl_instance.extract_info.return_value = {
            'id': 'test_id',
            'title': 'Test Video',
            'description': 'Test Description',
            'upload_date': '20240101',
            'duration': 300,
            'view_count': 1000,
            'channel': 'Test Channel',
            'channel_id': 'channel_123'
        }
        
        with patch('yt_dlp_transcripts.core.YouTubeTranscriptApi.fetch') as mock_transcript:
            mock_transcript.side_effect = Exception("No transcript")
            
            result = get_video_info("https://www.youtube.com/watch?v=test_id")
            
            assert result['video_id'] == 'test_id'
            assert result['transcript'] == ""  # Empty when no transcript


class TestCaptionKeys:
    """Test caption language matching"""

    def test_default_english_variants(self):
        from yt_dlp_transcripts.core import _caption_keys
        available = {'en-GB': [], 'fr': [], 'en': [], 'a.en': []}
        assert _caption_keys(available, ['en']) == ['en', 'a.en', 'en-GB']

    def test_preference_order(self):
        from yt_dlp_transcripts.core import _caption_keys
        available = {'en': [], 'ar': [], 'ar-SA': []}
        assert _caption_keys(available, ['ar', 'en']) == ['ar', 'ar-SA', 'en']


class TestSrt:
    """Timed cues and SubRip output"""

    def test_cues_to_srt(self):
        from yt_dlp_transcripts.core import cues_to_srt
        srt = cues_to_srt([(0, 4, 'Hello'), (2.5, 3, ' world '), (3661.25, 0, 'later'), (9, 1, '  ')])
        assert srt == ("1\n00:00:00,000 --> 00:00:02,500\nHello\n\n"
                       "2\n00:00:02,500 --> 00:00:05,500\nworld\n\n"
                       "3\n01:01:01,250 --> 01:01:03,250\nlater\n")

    def test_parse_json3(self):
        from yt_dlp_transcripts.core import _parse_captions
        content = '{"events": [{"tStartMs": 1200, "dDurationMs": 800, "segs": [{"utf8": "مرحبا"}, {"utf8": " بكم"}]}, {"tStartMs": 2000, "segs": [{"utf8": "\\n"}]}]}'
        assert _parse_captions(content, 'json3') == [(1.2, 0.8, 'مرحبا بكم')]

    def test_parse_srv1_and_srv3(self):
        from yt_dlp_transcripts.core import _parse_captions
        srv1 = '<transcript><text start="1.5" dur="2">it&amp;#39;s here</text></transcript>'
        assert _parse_captions(srv1, 'srv1') == [(1.5, 2.0, "it's here")]
        srv3 = '<timedtext format="3"><body><p t="500" d="1000"><s>one</s><s> two</s></p></body></timedtext>'
        assert _parse_captions(srv3, 'srv3') == [(0.5, 1.0, 'one two')]

    def test_video_info_has_srt(self):
        with patch('yt_dlp_transcripts.core.yt_dlp.YoutubeDL') as ydl, \
             patch('yt_dlp_transcripts.core.YouTubeTranscriptApi') as api:
            ydl.return_value.__enter__.return_value.extract_info.return_value = {'id': 'abc'}
            api.return_value.fetch.return_value = [MagicMock(text='Hi', start=1.0, duration=2.0)]
            info = get_video_info('https://youtu.be/abc')
        assert info['transcript'] == 'Hi'
        assert info['transcript_srt'] == '1\n00:00:01,000 --> 00:00:03,000\nHi\n'

    def test_save_video_widens_old_csv_and_writes_srt(self, tmp_path):
        import csv
        from yt_dlp_transcripts.core import save_video
        out = tmp_path / 'old.csv'
        out.write_text('video_id,title,transcript\r\nold1,Old,text\r\n', encoding='utf-8')
        save_video({'video_id': 'new1', 'title': 'A/B: test?', 'transcript': 'x',
                    'transcript_srt': '1\n00:00:00,000 --> 00:00:01,000\nx\n'}, str(out), str(tmp_path / 'srt'))
        rows = list(csv.DictReader(open(out, encoding='utf-8')))
        assert [r['video_id'] for r in rows] == ['old1', 'new1']
        assert rows[0]['transcript_srt'] == '' and rows[1]['transcript_srt'].startswith('1\n')
        assert (tmp_path / 'srt' / 'A_B_ test_ [new1].srt').exists()


class TestCLI:
    """Test command-line interface"""
    
    def test_cli_no_args(self):
        runner = CliRunner()
        result = runner.invoke(main, [])
        assert result.exit_code != 0  # Should fail when required -u is missing
        assert "Missing option" in result.output or "required" in result.output.lower()
    
    def test_cli_help(self):
        runner = CliRunner()
        result = runner.invoke(main, ['--help'])
        assert result.exit_code == 0
        assert "Download YouTube content information" in result.output
    
    @patch('yt_dlp_transcripts.core.process_single_video')
    def test_cli_auto_detect_video(self, mock_process):
        runner = CliRunner()
        result = runner.invoke(main, [
            '-u', 'https://www.youtube.com/watch?v=test_id',
            '-o', 'test.csv'
        ])
        assert "Detected URL type: video" in result.output
        mock_process.assert_called_once_with('https://www.youtube.com/watch?v=test_id', 'test.csv')
    
    @patch('yt_dlp_transcripts.core.process_playlist')
    def test_cli_auto_detect_playlist(self, mock_process):
        runner = CliRunner()
        result = runner.invoke(main, [
            '-u', 'https://www.youtube.com/playlist?list=PLtest',
            '-o', 'test.csv'
        ])
        assert "Detected URL type: playlist" in result.output
        mock_process.assert_called_once()
    
    @patch('yt_dlp_transcripts.core.process_channel')
    def test_cli_auto_detect_channel_videos(self, mock_process):
        runner = CliRunner()
        result = runner.invoke(main, [
            '-u', 'https://www.youtube.com/@channel/videos',
            '-o', 'test.csv'
        ])
        assert "Detected URL type: channel_videos" in result.output
        mock_process.assert_called_once_with('https://www.youtube.com/@channel/videos', 'test.csv', mode='videos')
    
    @patch('yt_dlp_transcripts.core.process_channel')
    def test_cli_auto_detect_channel_playlists(self, mock_process):
        runner = CliRunner()
        result = runner.invoke(main, [
            '-u', 'https://www.youtube.com/@channel/playlists',
            '-o', 'test.csv'
        ])
        assert "Detected URL type: channel_playlists" in result.output
        mock_process.assert_called_once_with('https://www.youtube.com/@channel/playlists', 'test.csv', mode='playlists')
    
    @patch('yt_dlp_transcripts.core.process_single_video')
    def test_cli_languages(self, mock_process):
        runner = CliRunner()
        runner.invoke(main, ['-u', 'https://youtu.be/abcdefghijk', '-o', 'x.csv', '-l', 'ar', '-l', 'en'])
        mock_process.assert_called_once_with('https://youtu.be/abcdefghijk', 'x.csv', languages=['ar', 'en'])

    @patch('yt_dlp_transcripts.core.process_playlist')
    def test_cli_srt_dir(self, mock_process):
        runner = CliRunner()
        runner.invoke(main, ['-u', 'https://www.youtube.com/playlist?list=PL1', '-o', 'p.csv', '--srt-dir', 'subs'])
        mock_process.assert_called_once_with('https://www.youtube.com/playlist?list=PL1', 'p.csv', srt_dir='subs')

    def test_cli_unknown_url(self):
        runner = CliRunner()
        result = runner.invoke(main, [
            '-u', 'https://example.com/not-youtube',
            '-o', 'test.csv'
        ])
        assert "Error: Could not determine URL type" in result.output
        assert "Supported URL formats:" in result.output


class TestCSVOutput:
    """Test CSV output functionality"""
    
    @patch('yt_dlp_transcripts.core.get_video_info')
    def test_process_single_video_csv(self, mock_get_info):
        mock_get_info.return_value = {
            'video_id': 'test_id',
            'title': 'Test Video',
            'url': 'https://www.youtube.com/watch?v=test_id',
            'description': 'Test',
            'transcript': 'Test transcript',
            'upload_date': '20240101',
            'duration': 300,
            'view_count': 1000,
            'channel': 'Test Channel',
            'channel_id': 'ch_123'
        }
        
        with tempfile.NamedTemporaryFile(mode='w', suffix='.csv', delete=False) as f:
            temp_file = f.name
        
        try:
            process_single_video('https://www.youtube.com/watch?v=test_id', temp_file)
            
            # Verify CSV was created correctly
            with open(temp_file, 'r') as f:
                reader = csv.DictReader(f)
                rows = list(reader)
                assert len(rows) == 1
                assert rows[0]['video_id'] == 'test_id'
                assert rows[0]['title'] == 'Test Video'
        finally:
            os.unlink(temp_file)
    
    @patch('yt_dlp_transcripts.core.get_video_info')
    def test_resume_capability(self, mock_get_info):
        """Test that already processed videos are skipped"""
        
        with tempfile.NamedTemporaryFile(mode='w', suffix='.csv', delete=False) as f:
            temp_file = f.name
            # Pre-populate with existing video
            writer = csv.DictWriter(f, fieldnames=['video_id', 'title'])
            writer.writeheader()
            writer.writerow({'video_id': 'existing_id', 'title': 'Existing Video'})
        
        try:
            # Try to process the same video again
            process_single_video('https://www.youtube.com/watch?v=existing_id', temp_file)
            
            # Verify it wasn't added twice
            with open(temp_file, 'r') as f:
                reader = csv.DictReader(f)
                rows = list(reader)
                assert len(rows) == 1
                assert rows[0]['video_id'] == 'existing_id'
            
            # get_video_info should not have been called
            mock_get_info.assert_not_called()
        finally:
            os.unlink(temp_file)


if __name__ == "__main__":
    pytest.main([__file__, "-v"])