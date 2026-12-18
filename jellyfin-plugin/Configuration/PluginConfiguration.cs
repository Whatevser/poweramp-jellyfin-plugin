using MediaBrowser.Model.Plugins;

namespace Jellyfin.Plugin.Powerfin.Configuration;

public class PluginConfiguration : BasePluginConfiguration
{
    /// <summary>
    /// Enable server-side 100-bar Poweramp seekbar waveform extraction using Jellyfin's bundled ffmpeg.
    /// </summary>
    public bool EnableWaveformExtraction { get; set; } = true;

    /// <summary>
    /// Enable on-demand deterministic audio transcode caching (e.g. FLAC -> Opus) with intact metadata & byte ranges.
    /// </summary>
    public bool EnableTranscodeCache { get; set; } = true;

    /// <summary>
    /// Default server-preferred transcode codec when clients request transcoded streams ("opus", "aac", or "mp3").
    /// </summary>
    public string DefaultTranscodeCodec { get; set; } = "opus";

    /// <summary>
    /// Default transcode bitrate in kbps (64-320).
    /// </summary>
    public int DefaultTranscodeBitrateKbps { get; set; } = 192;

    /// <summary>
    /// Maximum disk budget for server-side transcoded cache in gigabytes (0 = unlimited).
    /// </summary>
    public int MaxTranscodeCacheGb { get; set; } = 20;

    /// <summary>
    /// Maximum concurrent ffmpeg jobs for waveform extraction and transcoding.
    /// </summary>
    public int MaxFfmpegConcurrency { get; set; } = 2;

    /// <summary>
    /// Optional custom directory for Powerfin waveforms & transcode cache. Leave empty to use Jellyfin's plugin data path.
    /// </summary>
    public string CustomCacheDirectory { get; set; } = string.Empty;
}
