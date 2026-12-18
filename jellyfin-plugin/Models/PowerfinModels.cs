namespace Jellyfin.Plugin.Powerfin.Models;

public sealed class PowerfinPingResponse
{
    public string Plugin { get; set; } = "Powerfin";
    public string Version { get; set; } = "1.0.0";
    public string[] Capabilities { get; set; } =
    [
        "delta-sync",
        "waveforms",
        "range-audio",
        "transcode-cache",
        "lyrics",
        "scrobble"
    ];
    public bool WaveformsEnabled { get; set; }
    public bool TranscodeCacheEnabled { get; set; }
    public string DefaultTranscodeCodec { get; set; } = "opus";
    public int DefaultTranscodeBitrateKbps { get; set; } = 192;
}

public sealed class PowerfinTrackDto
{
    public string Id { get; set; } = string.Empty;
    public string Title { get; set; } = string.Empty;
    public string Artist { get; set; } = string.Empty;
    public string AlbumArtist { get; set; } = string.Empty;
    public string Album { get; set; } = string.Empty;
    public string AlbumId { get; set; } = string.Empty;
    public string Genre { get; set; } = string.Empty;
    public int TrackNumber { get; set; }
    public int DiscNumber { get; set; }
    public int Year { get; set; }
    public long DurationMs { get; set; }
    public int Bitrate { get; set; }
    public long SizeBytes { get; set; }
    public string Container { get; set; } = string.Empty;
    public string MimeType { get; set; } = "audio/mpeg";
    public string FileName { get; set; } = string.Empty;
    public bool IsFavorite { get; set; }
    public int PlayCount { get; set; }
    public bool HasCover { get; set; }
    public bool HasLyrics { get; set; }
    public string? WaveformBase64 { get; set; }
    public long ModifiedEpochMs { get; set; }
}

public sealed class PowerfinSyncResponse
{
    public string ServerCursorUtc { get; set; } = string.Empty;
    public bool FullSync { get; set; }
    public int TotalIndexed { get; set; }
    public List<PowerfinTrackDto> Tracks { get; set; } = new();
    public List<string> DeletedIds { get; set; } = new();
}

public sealed class PowerfinScrobbleRequest
{
    public string ItemId { get; set; } = string.Empty;
    public bool? MarkPlayed { get; set; }
    public bool? IsFavorite { get; set; }
    public long? PlayedAtEpochMs { get; set; }
}

public sealed class PowerfinLyricsResponse
{
    public string ItemId { get; set; } = string.Empty;
    public string Format { get; set; } = "lrc";
    public string Content { get; set; } = string.Empty;
}
