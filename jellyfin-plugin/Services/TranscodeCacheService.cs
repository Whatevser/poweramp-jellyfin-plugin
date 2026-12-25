using System.Collections.Concurrent;
using System.Diagnostics;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller.MediaEncoding;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Services;

/// <summary>
/// Handles fast deterministic on-disk audio transcode caching (Opus/AAC/MP3) using Jellyfin's
/// bundled ffmpeg binary so mobile clients ALWAYS receive exact Content-Length, intact metadata,
/// standard +faststart containers, and reliable HTTP 206 byte-range seeking from second 0.
/// </summary>
public sealed class TranscodeCacheService
{
    // Complexity 4 in libopus is ~2x faster than default 10 (~1.5s on Intel N100 for a 4-min track)
    // while remaining transparent at 192 kbps VBR.
    private const int OpusCompressionLevel = 4;

    private readonly IApplicationPaths _applicationPaths;
    private readonly IMediaEncoder _mediaEncoder;
    private readonly ILogger<TranscodeCacheService> _logger;
    private readonly ConcurrentDictionary<string, Task<(string FilePath, string MimeType)?>> _inFlight = new(StringComparer.Ordinal);
    private readonly SemaphoreSlim _ffmpegGate;

    public TranscodeCacheService(
        IApplicationPaths applicationPaths,
        IMediaEncoder mediaEncoder,
        ILogger<TranscodeCacheService> logger)
    {
        _applicationPaths = applicationPaths;
        _mediaEncoder = mediaEncoder;
        _logger = logger;

        var concurrency = Math.Clamp(Plugin.Instance?.Configuration.MaxFfmpegConcurrency ?? 2, 1, 8);
        _ffmpegGate = new SemaphoreSlim(concurrency, concurrency);
    }

    public string GetCacheRoot()
    {
        var custom = Plugin.Instance?.Configuration.CustomCacheDirectory;
        var root = !string.IsNullOrWhiteSpace(custom)
            ? custom
            : Path.Combine(_applicationPaths.DataPath, "powerfin");

        Directory.CreateDirectory(root);
        Directory.CreateDirectory(Path.Combine(root, "transcodes"));
        return root;
    }

    /// <summary>
    /// Returns a cached deterministic transcoded audio file with embedded tags and exact length,
    /// sharing a single background ffmpeg job across concurrent requests so client disconnects
    /// never waste work or duplicate transcodes.
    /// </summary>
    public async Task<(string FilePath, string MimeType)?> GetOrCreateTranscodeAsync(
        Guid itemId,
        string sourceFilePath,
        string requestedCodec,
        int requestedBitrateKbps,
        CancellationToken cancellationToken)
    {
        var codec = requestedCodec.ToLowerInvariant() switch
        {
            "opus" => "opus",
            "aac" => "aac",
            "mp3" => "mp3",
            _ => "opus"
        };

        int bitrate = Math.Clamp(requestedBitrateKbps, 64, 320);
        var aacEncoder = _mediaEncoder.SupportsEncoder("libfdk_aac") ? "libfdk_aac" : "aac";
        var (ext, mimeType, ffmpegCodec) = codec switch
        {
            // Wrap Opus in MP4/M4A (+faststart) instead of Ogg: identical libopus quality, size,
            // and ~1.5s encode speed, but includes a byte-0 moov frame seek table so Poweramp
            // seeks in 1 HTTP Range request instead of Ogg's 13-step binary search.
            "opus" => ("m4a", "audio/mp4", "libopus"),
            "aac" => ("m4a", "audio/mp4", aacEncoder),
            "mp3" => ("mp3", "audio/mpeg", "libmp3lame"),
            _ => ("m4a", "audio/mp4", "libopus")
        };

        var targetPath = Path.Combine(GetCacheRoot(), "transcodes", $"{itemId:N}_{codec}_{bitrate}.{ext}");
        if (File.Exists(targetPath))
        {
            TouchAccessTime(targetPath);
            return (targetPath, mimeType);
        }

        var cacheKey = $"{itemId:N}:{codec}:{bitrate}";
        var task = _inFlight.GetOrAdd(
            cacheKey,
            _ => Task.Run(() => RunTranscodeOnceAsync(cacheKey, itemId, sourceFilePath, codec, bitrate, ext, mimeType, ffmpegCodec, targetPath)));

        return await task.WaitAsync(cancellationToken).ConfigureAwait(false);
    }

    private async Task<(string FilePath, string MimeType)?> RunTranscodeOnceAsync(
        string cacheKey,
        Guid itemId,
        string sourceFilePath,
        string codec,
        int bitrate,
        string ext,
        string mimeType,
        string ffmpegCodec,
        string targetPath)
    {
        await _ffmpegGate.WaitAsync(CancellationToken.None).ConfigureAwait(false);
        try
        {
            if (File.Exists(targetPath))
            {
                TouchAccessTime(targetPath);
                return (targetPath, mimeType);
            }

            var ffmpegPath = _mediaEncoder.EncoderPath;
            if (string.IsNullOrWhiteSpace(ffmpegPath))
            {
                return null;
            }

            var tmpPath = $"{targetPath}.{Guid.NewGuid():N}.tmp.{ext}";
            var psi = new ProcessStartInfo
            {
                FileName = ffmpegPath,
                RedirectStandardError = true,
                UseShellExecute = false,
                CreateNoWindow = true
            };

            psi.ArgumentList.Add("-y");
            psi.ArgumentList.Add("-v");
            psi.ArgumentList.Add("error");
            psi.ArgumentList.Add("-i");
            psi.ArgumentList.Add(sourceFilePath);
            psi.ArgumentList.Add("-map");
            psi.ArgumentList.Add("0:a:0");
            psi.ArgumentList.Add("-map_metadata");
            psi.ArgumentList.Add("0");
            psi.ArgumentList.Add("-c:a");
            psi.ArgumentList.Add(ffmpegCodec);
            psi.ArgumentList.Add("-b:a");
            psi.ArgumentList.Add($"{bitrate}k");

            if (codec == "opus")
            {
                psi.ArgumentList.Add("-compression_level");
                psi.ArgumentList.Add(OpusCompressionLevel.ToString());
                psi.ArgumentList.Add("-movflags");
                psi.ArgumentList.Add("+faststart");
                psi.ArgumentList.Add("-f");
                psi.ArgumentList.Add("mp4");
            }
            else if (codec == "aac")
            {
                psi.ArgumentList.Add("-movflags");
                psi.ArgumentList.Add("+faststart");
                psi.ArgumentList.Add("-f");
                psi.ArgumentList.Add("mp4");
            }
            else if (codec == "mp3")
            {
                psi.ArgumentList.Add("-id3v2_version");
                psi.ArgumentList.Add("3");
            }

            psi.ArgumentList.Add(tmpPath);

            using var process = Process.Start(psi);
            if (process is null)
            {
                return null;
            }

            var stderr = await process.StandardError.ReadToEndAsync().ConfigureAwait(false);
            await process.WaitForExitAsync().ConfigureAwait(false);

            if (process.ExitCode != 0 || !File.Exists(tmpPath) || new FileInfo(tmpPath).Length <= 0)
            {
                _logger.LogWarning(
                    "Powerfin ffmpeg transcode failed ({ExitCode}) for {ItemId} ({Codec} {Bitrate}k): {Error}",
                    process.ExitCode,
                    itemId,
                    codec,
                    bitrate,
                    stderr);
                TryDelete(tmpPath);
                return null;
            }

            File.Move(tmpPath, targetPath, overwrite: true);
            EnforceTranscodeCacheCap();
            return (targetPath, mimeType);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Powerfin transcode failed for {ItemId}", itemId);
            return null;
        }
        finally
        {
            _inFlight.TryRemove(cacheKey, out _);
            _ffmpegGate.Release();
        }
    }

    /// <summary>
    /// Deletes any server-side transcoded cache files belonging to a removed Jellyfin item.
    /// </summary>
    public int DeleteTranscodesForItem(Guid itemId)
    {
        var dir = new DirectoryInfo(Path.Combine(GetCacheRoot(), "transcodes"));
        if (!dir.Exists)
        {
            return 0;
        }

        int deleted = 0;
        var prefix = $"{itemId:N}_";
        foreach (var file in dir.GetFiles($"{prefix}*"))
        {
            TryDelete(file.FullName);
            deleted++;
        }

        return deleted;
    }

    private void EnforceTranscodeCacheCap()
    {
        int maxGb = Plugin.Instance?.Configuration.MaxTranscodeCacheGb ?? 20;
        if (maxGb <= 0)
        {
            return;
        }

        long maxBytes = maxGb * 1024L * 1024L * 1024L;
        var dir = new DirectoryInfo(Path.Combine(GetCacheRoot(), "transcodes"));
        if (!dir.Exists)
        {
            return;
        }

        var files = dir.GetFiles()
            .Where(f => !f.Name.Contains(".tmp.", StringComparison.OrdinalIgnoreCase)
                && !f.Name.EndsWith(".tmp", StringComparison.OrdinalIgnoreCase))
            .OrderBy(f => f.LastAccessTimeUtc)
            .ToList();

        long totalBytes = files.Sum(f => f.Length);
        foreach (var file in files)
        {
            if (totalBytes <= maxBytes)
            {
                break;
            }

            long len = file.Length;
            TryDelete(file.FullName);
            totalBytes -= len;
        }
    }

    private static void TouchAccessTime(string path)
    {
        try
        {
            File.SetLastAccessTimeUtc(path, DateTime.UtcNow);
        }
        catch
        {
            // Ignore non-critical timestamp update failures.
        }
    }

    private static void TryDelete(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch
        {
            // Ignore cleanup race conditions.
        }
    }
}
