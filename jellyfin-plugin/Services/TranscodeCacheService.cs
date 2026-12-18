using System.Collections.Concurrent;
using System.Diagnostics;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller.MediaEncoding;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Services;

/// <summary>
/// Handles deterministic on-disk audio transcode caching (Opus/AAC/MP3) using Jellyfin's
/// bundled ffmpeg binary so mobile clients get intact metadata and exact HTTP 206 byte ranges.
/// </summary>
public sealed class TranscodeCacheService
{
    private readonly IApplicationPaths _applicationPaths;
    private readonly IMediaEncoder _mediaEncoder;
    private readonly ILogger<TranscodeCacheService> _logger;
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _itemLocks = new();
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
    /// Returns a cached deterministic transcoded audio file with embedded tags,
    /// allowing ASP.NET Core PhysicalFile(..., enableRangeProcessing: true) to serve exact HTTP 206 byte ranges.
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
        var (ext, mimeType, ffmpegCodec) = codec switch
        {
            "opus" => ("opus", "audio/ogg", "libopus"),
            "aac" => ("m4a", "audio/mp4", "aac"),
            "mp3" => ("mp3", "audio/mpeg", "libmp3lame"),
            _ => ("opus", "audio/ogg", "libopus")
        };

        var targetPath = Path.Combine(GetCacheRoot(), "transcodes", $"{itemId:N}_{codec}_{bitrate}.{ext}");
        if (File.Exists(targetPath))
        {
            try
            {
                File.SetLastAccessTimeUtc(targetPath, DateTime.UtcNow);
            }
            catch
            {
                // Ignore non-critical timestamp update failures.
            }

            return (targetPath, mimeType);
        }

        var itemLock = _itemLocks.GetOrAdd($"xc:{itemId:N}:{codec}:{bitrate}", _ => new SemaphoreSlim(1, 1));
        await itemLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (File.Exists(targetPath))
            {
                return (targetPath, mimeType);
            }

            await _ffmpegGate.WaitAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                var ffmpegPath = _mediaEncoder.EncoderPath;
                if (string.IsNullOrWhiteSpace(ffmpegPath))
                {
                    return null;
                }

                var tmpPath = targetPath + $".{Guid.NewGuid():N}.tmp.{ext}";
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

                if (codec == "aac")
                {
                    psi.ArgumentList.Add("-movflags");
                    psi.ArgumentList.Add("+faststart");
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

                var stderr = await process.StandardError.ReadToEndAsync(cancellationToken).ConfigureAwait(false);
                await process.WaitForExitAsync(cancellationToken).ConfigureAwait(false);

                if (process.ExitCode != 0 || !File.Exists(tmpPath))
                {
                    _logger.LogWarning("Powerfin ffmpeg transcode failed ({ExitCode}) for {ItemId}: {Error}", process.ExitCode, itemId, stderr);
                    TryDelete(tmpPath);
                    return null;
                }

                File.Move(tmpPath, targetPath, overwrite: true);
                EnforceTranscodeCacheCap();
                return (targetPath, mimeType);
            }
            finally
            {
                _ffmpegGate.Release();
            }
        }
        finally
        {
            itemLock.Release();
        }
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
            .Where(f => !f.Name.EndsWith(".tmp", StringComparison.OrdinalIgnoreCase))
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
