using System.Collections.Concurrent;
using System.Diagnostics;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller.MediaEncoding;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Services;

/// <summary>
/// Handles server-side 100-bar Poweramp waveform extraction and deterministic
/// on-disk audio transcode caching using Jellyfin's bundled ffmpeg binary.
/// </summary>
public sealed class WaveformAndTranscodeService
{
    private const int WaveformBars = 100;

    private readonly IApplicationPaths _applicationPaths;
    private readonly IMediaEncoder _mediaEncoder;
    private readonly ILogger<WaveformAndTranscodeService> _logger;
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _itemLocks = new();
    private readonly SemaphoreSlim _ffmpegGate;

    public WaveformAndTranscodeService(
        IApplicationPaths applicationPaths,
        IMediaEncoder mediaEncoder,
        ILogger<WaveformAndTranscodeService> logger)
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
        Directory.CreateDirectory(Path.Combine(root, "waveforms"));
        Directory.CreateDirectory(Path.Combine(root, "transcodes"));
        return root;
    }

    public string GetWaveformPath(Guid itemId)
        => Path.Combine(GetCacheRoot(), "waveforms", $"{itemId:N}.bin");

    public string? TryReadCachedWaveformBase64(Guid itemId)
    {
        var path = GetWaveformPath(itemId);
        if (!File.Exists(path))
        {
            return null;
        }

        try
        {
            var bytes = File.ReadAllBytes(path);
            return bytes.Length == WaveformBars * sizeof(float)
                ? Convert.ToBase64String(bytes)
                : null;
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed reading cached waveform for {ItemId}", itemId);
            return null;
        }
    }

    /// <summary>
    /// Computes 100 normalized float32 amplitude peaks (-1..1 / 0..1) suitable for Poweramp COLUMN_TRACK_WAVE.
    /// </summary>
    public async Task<byte[]?> GetOrComputeWaveformAsync(Guid itemId, string sourceFilePath, CancellationToken cancellationToken)
    {
        var wavePath = GetWaveformPath(itemId);
        if (File.Exists(wavePath))
        {
            return await File.ReadAllBytesAsync(wavePath, cancellationToken).ConfigureAwait(false);
        }

        if (string.IsNullOrWhiteSpace(sourceFilePath) || !File.Exists(sourceFilePath))
        {
            return null;
        }

        var itemLock = _itemLocks.GetOrAdd($"wave:{itemId:N}", _ => new SemaphoreSlim(1, 1));
        await itemLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (File.Exists(wavePath))
            {
                return await File.ReadAllBytesAsync(wavePath, cancellationToken).ConfigureAwait(false);
            }

            await _ffmpegGate.WaitAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                var samples = await DecodeMonoSamplesAsync(sourceFilePath, cancellationToken).ConfigureAwait(false);
                if (samples.Count == 0)
                {
                    return null;
                }

                var peaks = new float[WaveformBars];
                float maxPeak = 0.0001f;
                int chunkSize = Math.Max(1, samples.Count / WaveformBars);

                for (int i = 0; i < WaveformBars; i++)
                {
                    int start = i * chunkSize;
                    int end = i == WaveformBars - 1 ? samples.Count : Math.Min(samples.Count, start + chunkSize);
                    float localMax = 0f;
                    for (int j = start; j < end; j++)
                    {
                        float abs = Math.Abs(samples[j]);
                        if (abs > localMax)
                        {
                            localMax = abs;
                        }
                    }

                    peaks[i] = localMax;
                    if (localMax > maxPeak)
                    {
                        maxPeak = localMax;
                    }
                }

                var rawBytes = new byte[WaveformBars * sizeof(float)];
                for (int i = 0; i < WaveformBars; i++)
                {
                    float normalized = Math.Clamp(peaks[i] / maxPeak, 0.02f, 1.0f);
                    BitConverter.TryWriteBytes(rawBytes.AsSpan(i * sizeof(float), sizeof(float)), normalized);
                }

                var tmpPath = wavePath + ".tmp";
                await File.WriteAllBytesAsync(tmpPath, rawBytes, cancellationToken).ConfigureAwait(false);
                File.Move(tmpPath, wavePath, overwrite: true);
                return rawBytes;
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

    private async Task<List<float>> DecodeMonoSamplesAsync(string sourcePath, CancellationToken cancellationToken)
    {
        var ffmpegPath = _mediaEncoder.EncoderPath;
        if (string.IsNullOrWhiteSpace(ffmpegPath))
        {
            return new List<float>();
        }

        var psi = new ProcessStartInfo
        {
            FileName = ffmpegPath,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };

        psi.ArgumentList.Add("-v");
        psi.ArgumentList.Add("error");
        psi.ArgumentList.Add("-i");
        psi.ArgumentList.Add(sourcePath);
        psi.ArgumentList.Add("-vn");
        psi.ArgumentList.Add("-ac");
        psi.ArgumentList.Add("1");
        psi.ArgumentList.Add("-ar");
        psi.ArgumentList.Add("2000");
        psi.ArgumentList.Add("-f");
        psi.ArgumentList.Add("f32le");
        psi.ArgumentList.Add("pipe:1");

        using var process = Process.Start(psi);
        if (process is null)
        {
            return new List<float>();
        }

        using var ms = new MemoryStream();
        await process.StandardOutput.BaseStream.CopyToAsync(ms, cancellationToken).ConfigureAwait(false);
        await process.WaitForExitAsync(cancellationToken).ConfigureAwait(false);

        var bytes = ms.ToArray();
        int floatCount = bytes.Length / sizeof(float);
        var result = new List<float>(floatCount);
        for (int i = 0; i < floatCount; i++)
        {
            float val = BitConverter.ToSingle(bytes, i * sizeof(float));
            if (float.IsFinite(val))
            {
                result.Add(val);
            }
        }

        return result;
    }

    /// <summary>
    /// Returns a cached deterministic transcoded audio file with embedded tags & cover art,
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
