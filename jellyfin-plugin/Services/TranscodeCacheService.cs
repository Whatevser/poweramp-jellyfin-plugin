using System.Diagnostics;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller.MediaEncoding;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Services;

/// <summary>
/// Handles live-streamed, deterministically cached audio transcoding (Opus/AAC/MP3) using
/// Jellyfin's bundled ffmpeg binary:
///  - Cache hit: serves cached file directly with exact Content-Length & HTTP 206 byte ranges.
///  - Cache miss: starts one shared background ffmpeg pipe producing streamable output immediately
///    (Ogg/Opus, MP3, or fragmented MP4 for AAC), letting HTTP clients tail chunks live within ~50-100ms
///    while simultaneously committing the completed file (faststart-remuxed for AAC) to the server cache.
/// </summary>
public sealed class TranscodeCacheService
{
    private const int StreamBufferBytes = 16 * 1024;
    private const int OpusCompressionLevel = 6;

    private readonly IApplicationPaths _applicationPaths;
    private readonly IMediaEncoder _mediaEncoder;
    private readonly ILogger<TranscodeCacheService> _logger;
    private readonly object _sessionsLock = new();
    private readonly Dictionary<string, LiveTranscodeSession> _activeSessions = new(StringComparer.Ordinal);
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

    public (string FilePath, string MimeType)? TryGetCachedTranscode(
        Guid itemId,
        string requestedCodec,
        int requestedBitrateKbps)
    {
        var spec = ResolveSpec(itemId, requestedCodec, requestedBitrateKbps);
        if (!File.Exists(spec.TargetPath))
        {
            return null;
        }

        try
        {
            var info = new FileInfo(spec.TargetPath);
            if (info.Length <= 0)
            {
                return null;
            }

            File.SetLastAccessTimeUtc(spec.TargetPath, DateTime.UtcNow);
        }
        catch
        {
            // Ignore non-critical timestamp update failures.
        }

        return (spec.TargetPath, spec.MimeType);
    }

    /// <summary>
    /// Returns an in-progress live transcode session (starting one if needed), or null if the
    /// final cached file is already ready on disk or ffmpeg is unavailable.
    /// </summary>
    public LiveTranscodeSession? GetOrStartLiveTranscode(
        Guid itemId,
        string sourceFilePath,
        string requestedCodec,
        int requestedBitrateKbps)
    {
        var ffmpegPath = _mediaEncoder.EncoderPath;
        if (string.IsNullOrWhiteSpace(ffmpegPath))
        {
            return null;
        }

        var spec = ResolveSpec(itemId, requestedCodec, requestedBitrateKbps);

        lock (_sessionsLock)
        {
            if (_activeSessions.TryGetValue(spec.CacheKey, out var existing))
            {
                return existing;
            }

            if (File.Exists(spec.TargetPath))
            {
                return null;
            }

            var session = new LiveTranscodeSession(
                service: this,
                spec: spec,
                sourceFilePath: sourceFilePath,
                ffmpegPath: ffmpegPath);

            _activeSessions[spec.CacheKey] = session;
            session.StartBackground();
            return session;
        }
    }

    private void RemoveActiveSession(string cacheKey, LiveTranscodeSession session)
    {
        lock (_sessionsLock)
        {
            if (_activeSessions.TryGetValue(cacheKey, out var current) && ReferenceEquals(current, session))
            {
                _activeSessions.Remove(cacheKey);
            }
        }
    }

    private TranscodeSpec ResolveSpec(Guid itemId, string requestedCodec, int requestedBitrateKbps)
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
        var cacheKey = $"{itemId:N}:{codec}:{bitrate}";
        return new TranscodeSpec(itemId, cacheKey, codec, bitrate, ext, mimeType, ffmpegCodec, targetPath);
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

    internal sealed record TranscodeSpec(
        Guid ItemId,
        string CacheKey,
        string Codec,
        int Bitrate,
        string Ext,
        string MimeType,
        string FfmpegCodec,
        string TargetPath);

    /// <summary>
    /// Represents a single in-flight ffmpeg transcode writing streamable chunks to disk so
    /// one or more HTTP clients can tail it live while the completed file is committed to cache.
    /// </summary>
    public sealed class LiveTranscodeSession
    {
        private readonly TranscodeCacheService _service;
        private readonly TranscodeSpec _spec;
        private readonly string _sourceFilePath;
        private readonly string _ffmpegPath;
        private readonly string _streamTmpPath;

        private readonly object _sync = new();
        private string _readablePath;
        private long _bytesWritten;
        private bool _streamEnded;
        private bool _failed;
        private int _activeReaders;
        private bool _deleteStreamTmpWhenIdle;
        private TaskCompletionSource<bool> _progressTcs = NewTcs();
        private readonly TaskCompletionSource<bool> _cacheReadyTcs = NewTcs();

        internal LiveTranscodeSession(
            TranscodeCacheService service,
            TranscodeSpec spec,
            string sourceFilePath,
            string ffmpegPath)
        {
            _service = service;
            _spec = spec;
            _sourceFilePath = sourceFilePath;
            _ffmpegPath = ffmpegPath;
            _streamTmpPath = $"{spec.TargetPath}.{Guid.NewGuid():N}.stream.tmp";
            _readablePath = _streamTmpPath;
        }

        public string MimeType => _spec.MimeType;

        internal void StartBackground()
        {
            _ = Task.Run(RunProducerAsync);
        }

        public void AcquireReader()
        {
            lock (_sync)
            {
                _activeReaders++;
            }
        }

        public void ReleaseReader()
        {
            bool shouldDeleteTmp = false;
            lock (_sync)
            {
                if (_activeReaders > 0)
                {
                    _activeReaders--;
                }

                if (_activeReaders == 0 && _deleteStreamTmpWhenIdle)
                {
                    shouldDeleteTmp = true;
                    _deleteStreamTmpWhenIdle = false;
                }
            }

            if (shouldDeleteTmp)
            {
                TryDelete(_streamTmpPath);
            }
        }

        public async Task<bool> WaitForFirstBytesAsync(CancellationToken cancellationToken)
        {
            while (true)
            {
                Task<bool> waitTask;
                lock (_sync)
                {
                    if (_bytesWritten > 0)
                    {
                        return true;
                    }

                    if (_failed || _streamEnded)
                    {
                        return false;
                    }

                    waitTask = _progressTcs.Task;
                }

                await waitTask.WaitAsync(cancellationToken).ConfigureAwait(false);
            }
        }

        public async Task<bool> WaitForCacheReadyAsync(CancellationToken cancellationToken)
        {
            return await _cacheReadyTcs.Task.WaitAsync(cancellationToken).ConfigureAwait(false);
        }

        /// <summary>
        /// Tails the growing live-transcoded stream file from byte 0 into <paramref name="destination"/>,
        /// flushing every chunk immediately so reverse/forward proxies never stall playback startup.
        /// Caller MUST hold <see cref="AcquireReader"/> / <see cref="ReleaseReader"/> around this call.
        /// </summary>
        public async Task CopyLiveStreamToAsync(Stream destination, CancellationToken cancellationToken)
        {
            using var reader = OpenStreamForReading();
            var buffer = new byte[StreamBufferBytes];
            long offset = 0;

            while (true)
            {
                long available;
                bool ended;
                bool failed;
                Task<bool>? waitTask = null;

                lock (_sync)
                {
                    available = _bytesWritten;
                    ended = _streamEnded;
                    failed = _failed;
                    if (offset >= available && !ended && !failed)
                    {
                        waitTask = _progressTcs.Task;
                    }
                }

                if (offset < available)
                {
                    int toRead = (int)Math.Min(buffer.Length, available - offset);
                    int n = await reader.ReadAsync(buffer.AsMemory(0, toRead), cancellationToken).ConfigureAwait(false);
                    if (n > 0)
                    {
                        await destination.WriteAsync(buffer.AsMemory(0, n), cancellationToken).ConfigureAwait(false);
                        await destination.FlushAsync(cancellationToken).ConfigureAwait(false);
                        offset += n;
                        continue;
                    }

                    if (!ended && !failed)
                    {
                        await Task.Delay(5, cancellationToken).ConfigureAwait(false);
                        continue;
                    }
                }

                if (ended || failed)
                {
                    break;
                }

                if (waitTask is not null)
                {
                    await waitTask.WaitAsync(cancellationToken).ConfigureAwait(false);
                }
            }
        }

        private FileStream OpenStreamForReading()
        {
            string firstPath;
            lock (_sync)
            {
                firstPath = _readablePath;
            }

            try
            {
                return new FileStream(
                    firstPath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete,
                    bufferSize: StreamBufferBytes,
                    useAsync: true);
            }
            catch (FileNotFoundException)
            {
                string updatedPath;
                lock (_sync)
                {
                    updatedPath = _readablePath;
                }

                return new FileStream(
                    updatedPath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete,
                    bufferSize: StreamBufferBytes,
                    useAsync: true);
            }
        }

        private async Task RunProducerAsync()
        {
            await _service._ffmpegGate.WaitAsync(CancellationToken.None).ConfigureAwait(false);
            try
            {
                if (File.Exists(_spec.TargetPath))
                {
                    MarkAlreadyCached();
                    return;
                }

                var psi = BuildLiveFfmpegStartInfo();
                using var process = Process.Start(psi);
                if (process is null)
                {
                    MarkFailed();
                    return;
                }

                var stderrTask = process.StandardError.ReadToEndAsync();
                long totalWritten = 0;

                await using (var writer = new FileStream(
                    _streamTmpPath,
                    FileMode.Create,
                    FileAccess.Write,
                    FileShare.ReadWrite | FileShare.Delete,
                    bufferSize: StreamBufferBytes,
                    useAsync: true))
                {
                    var buffer = new byte[StreamBufferBytes];
                    var stdout = process.StandardOutput.BaseStream;
                    int read;
                    while ((read = await stdout.ReadAsync(buffer.AsMemory(0, buffer.Length)).ConfigureAwait(false)) > 0)
                    {
                        await writer.WriteAsync(buffer.AsMemory(0, read)).ConfigureAwait(false);
                        await writer.FlushAsync().ConfigureAwait(false);
                        totalWritten += read;
                        UpdateProgress(totalWritten);
                    }
                }

                var stderr = await stderrTask.ConfigureAwait(false);
                await process.WaitForExitAsync().ConfigureAwait(false);

                if (process.ExitCode != 0 || totalWritten <= 0)
                {
                    _service._logger.LogWarning(
                        "Powerfin live ffmpeg transcode failed ({ExitCode}) for {ItemId} ({Codec} {Bitrate}k): {Error}",
                        process.ExitCode,
                        _spec.ItemId,
                        _spec.Codec,
                        _spec.Bitrate,
                        stderr);
                    MarkFailed();
                    return;
                }

                // Signal live tailing readers immediately that the stream hit clean EOF.
                SignalStreamEnded();

                // Commit the final seekable cache file on disk.
                bool committed = await CommitCacheFileAsync().ConfigureAwait(false);
                if (committed)
                {
                    _service.EnforceTranscodeCacheCap();
                }

                MarkCacheReady(committed);
            }
            catch (Exception ex)
            {
                _service._logger.LogWarning(ex, "Powerfin live transcode crashed for {ItemId}", _spec.ItemId);
                MarkFailed();
            }
            finally
            {
                _service.RemoveActiveSession(_spec.CacheKey, this);
                _service._ffmpegGate.Release();
            }
        }

        private ProcessStartInfo BuildLiveFfmpegStartInfo()
        {
            var psi = new ProcessStartInfo
            {
                FileName = _ffmpegPath,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false,
                CreateNoWindow = true
            };

            psi.ArgumentList.Add("-y");
            psi.ArgumentList.Add("-v");
            psi.ArgumentList.Add("error");
            psi.ArgumentList.Add("-i");
            psi.ArgumentList.Add(_sourceFilePath);
            psi.ArgumentList.Add("-map");
            psi.ArgumentList.Add("0:a:0");
            psi.ArgumentList.Add("-map_metadata");
            psi.ArgumentList.Add("0");
            psi.ArgumentList.Add("-c:a");
            psi.ArgumentList.Add(_spec.FfmpegCodec);
            psi.ArgumentList.Add("-b:a");
            psi.ArgumentList.Add($"{_spec.Bitrate}k");

            if (_spec.Codec == "opus")
            {
                psi.ArgumentList.Add("-compression_level");
                psi.ArgumentList.Add(OpusCompressionLevel.ToString());
                psi.ArgumentList.Add("-f");
                psi.ArgumentList.Add("ogg");
            }
            else if (_spec.Codec == "mp3")
            {
                psi.ArgumentList.Add("-id3v2_version");
                psi.ArgumentList.Add("3");
                psi.ArgumentList.Add("-f");
                psi.ArgumentList.Add("mp3");
            }
            else if (_spec.Codec == "aac")
            {
                // Fragmented MP4 streams immediately from byte 0; faststart remux runs right after EOF.
                psi.ArgumentList.Add("-movflags");
                psi.ArgumentList.Add("frag_keyframe+empty_moov+default_base_moof");
                psi.ArgumentList.Add("-frag_duration");
                psi.ArgumentList.Add("500000");
                psi.ArgumentList.Add("-f");
                psi.ArgumentList.Add("mp4");
            }

            psi.ArgumentList.Add("pipe:1");
            return psi;
        }

        private async Task<bool> CommitCacheFileAsync()
        {
            if (_spec.Codec == "aac")
            {
                // Lossless ~30ms remux turns the live fragmented MP4 into a standard faststart .m4a
                // while in-flight readers safely finish tailing _streamTmpPath.
                var fastTmpPath = $"{_spec.TargetPath}.{Guid.NewGuid():N}.fast.tmp";
                try
                {
                    var psi = new ProcessStartInfo
                    {
                        FileName = _ffmpegPath,
                        RedirectStandardError = true,
                        UseShellExecute = false,
                        CreateNoWindow = true
                    };
                    psi.ArgumentList.Add("-y");
                    psi.ArgumentList.Add("-v");
                    psi.ArgumentList.Add("error");
                    psi.ArgumentList.Add("-i");
                    psi.ArgumentList.Add(_streamTmpPath);
                    psi.ArgumentList.Add("-c");
                    psi.ArgumentList.Add("copy");
                    psi.ArgumentList.Add("-map_metadata");
                    psi.ArgumentList.Add("0");
                    psi.ArgumentList.Add("-movflags");
                    psi.ArgumentList.Add("+faststart");
                    psi.ArgumentList.Add("-f");
                    psi.ArgumentList.Add("mp4");
                    psi.ArgumentList.Add(fastTmpPath);

                    using var remux = Process.Start(psi);
                    if (remux is not null)
                    {
                        var errTask = remux.StandardError.ReadToEndAsync();
                        await remux.WaitForExitAsync().ConfigureAwait(false);
                        _ = await errTask.ConfigureAwait(false);
                        if (remux.ExitCode == 0 && File.Exists(fastTmpPath) && new FileInfo(fastTmpPath).Length > 0)
                        {
                            File.Move(fastTmpPath, _spec.TargetPath, overwrite: true);
                            ScheduleStreamTmpCleanup();
                            return true;
                        }
                    }

                    TryDelete(fastTmpPath);
                    // Fallback: fragmented MP4 is still valid audio/mp4.
                    File.Copy(_streamTmpPath, _spec.TargetPath, overwrite: true);
                    ScheduleStreamTmpCleanup();
                    return true;
                }
                catch
                {
                    TryDelete(fastTmpPath);
                    ScheduleStreamTmpCleanup();
                    return false;
                }
            }

            // Opus and MP3 live output is already a standard seekable file.
            try
            {
                File.Move(_streamTmpPath, _spec.TargetPath, overwrite: true);
                lock (_sync)
                {
                    _readablePath = _spec.TargetPath;
                }

                return true;
            }
            catch (IOException)
            {
                // Fallback for platforms that disallow renaming an open file.
                try
                {
                    File.Copy(_streamTmpPath, _spec.TargetPath, overwrite: true);
                    ScheduleStreamTmpCleanup();
                    return true;
                }
                catch
                {
                    ScheduleStreamTmpCleanup();
                    return false;
                }
            }
        }

        private void ScheduleStreamTmpCleanup()
        {
            bool deleteNow = false;
            lock (_sync)
            {
                if (_activeReaders == 0)
                {
                    deleteNow = true;
                }
                else
                {
                    _deleteStreamTmpWhenIdle = true;
                }
            }

            if (deleteNow)
            {
                TryDelete(_streamTmpPath);
            }
        }

        private void UpdateProgress(long bytesWritten)
        {
            TaskCompletionSource<bool> toSignal;
            lock (_sync)
            {
                _bytesWritten = bytesWritten;
                toSignal = _progressTcs;
                _progressTcs = NewTcs();
            }

            toSignal.TrySetResult(true);
        }

        private void SignalStreamEnded()
        {
            TaskCompletionSource<bool> toSignal;
            lock (_sync)
            {
                _streamEnded = true;
                toSignal = _progressTcs;
                _progressTcs = NewTcs();
            }

            toSignal.TrySetResult(true);
        }

        private void MarkCacheReady(bool success)
        {
            _cacheReadyTcs.TrySetResult(success);
        }

        private void MarkAlreadyCached()
        {
            TaskCompletionSource<bool> toSignal;
            lock (_sync)
            {
                _readablePath = _spec.TargetPath;
                _bytesWritten = new FileInfo(_spec.TargetPath).Length;
                _streamEnded = true;
                toSignal = _progressTcs;
                _progressTcs = NewTcs();
            }

            toSignal.TrySetResult(true);
            _cacheReadyTcs.TrySetResult(true);
        }

        private void MarkFailed()
        {
            TaskCompletionSource<bool> toSignal;
            bool deleteNow = false;
            lock (_sync)
            {
                _failed = true;
                _streamEnded = true;
                toSignal = _progressTcs;
                _progressTcs = NewTcs();
                if (_activeReaders == 0)
                {
                    deleteNow = true;
                }
                else
                {
                    _deleteStreamTmpWhenIdle = true;
                }
            }

            if (deleteNow)
            {
                TryDelete(_streamTmpPath);
            }

            toSignal.TrySetResult(false);
            _cacheReadyTcs.TrySetResult(false);
        }

        private static TaskCompletionSource<bool> NewTcs() =>
            new(TaskCreationOptions.RunContinuationsAsynchronously);
    }
}
