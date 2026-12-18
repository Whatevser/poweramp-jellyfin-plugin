using System.Globalization;
using System.Security.Claims;
using Jellyfin.Plugin.Powerfin.Models;
using Jellyfin.Plugin.Powerfin.Services;
using MediaBrowser.Controller.Entities.Audio;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.Mvc;

namespace Jellyfin.Plugin.Powerfin.Api;

/// <summary>
/// Authenticated Powerfin API endpoints hosted directly inside Jellyfin 12.x:
///  - GET /Powerfin/ping             (plugin health & capability discovery)
///  - GET /Powerfin/sync             (sub-second full/delta music catalog sync)
///  - GET /Powerfin/audio/{itemId}   (live-streamed + server-cached Opus/AAC/MP3 transcoding & byte-range originals)
/// </summary>
[ApiController]
[Route("Powerfin")]
[Authorize]
public sealed class PowerfinController : ControllerBase
{
    private readonly ILibraryManager _libraryManager;
    private readonly IUserManager _userManager;
    private readonly PowerfinIndexService _indexService;
    private readonly TranscodeCacheService _transcodeService;

    public PowerfinController(
        ILibraryManager libraryManager,
        IUserManager userManager,
        PowerfinIndexService indexService,
        TranscodeCacheService transcodeService)
    {
        _libraryManager = libraryManager;
        _userManager = userManager;
        _indexService = indexService;
        _transcodeService = transcodeService;
    }

    /// <summary>
    /// Capability discovery endpoint used by the Android app to enable Enhanced Plugin Mode.
    /// </summary>
    [HttpGet("ping")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    public ActionResult<PowerfinPingResponse> Ping()
    {
        var cfg = Plugin.Instance?.Configuration;
        bool transcodeEnabled = cfg?.EnableTranscodeCache ?? true;
        var caps = transcodeEnabled
            ? new[] { "delta-sync", "range-audio", "transcode-cache", "live-transcode" }
            : new[] { "delta-sync", "range-audio" };

        return Ok(new PowerfinPingResponse
        {
            Version = Plugin.Instance?.Version.ToString() ?? "1.1.1.0",
            Capabilities = caps,
            TranscodeCacheEnabled = transcodeEnabled,
            DefaultTranscodeCodec = cfg?.DefaultTranscodeCodec ?? "opus",
            DefaultTranscodeBitrateKbps = cfg?.DefaultTranscodeBitrateKbps ?? 192
        });
    }

    /// <summary>
    /// Fast full or delta music catalog sync scoped strictly to the authenticated Jellyfin user.
    /// </summary>
    [HttpGet("sync")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status401Unauthorized)]
    public ActionResult<PowerfinSyncResponse> Sync([FromQuery] string? since)
    {
        if (!TryGetAuthenticatedUserId(out var userId))
        {
            return Unauthorized();
        }

        DateTime? sinceUtc = null;
        if (!string.IsNullOrWhiteSpace(since)
            && DateTime.TryParse(since, CultureInfo.InvariantCulture, DateTimeStyles.AdjustToUniversal, out var parsed))
        {
            sinceUtc = parsed;
        }

        var response = _indexService.BuildDeltaSync(userId, sinceUtc);
        return Ok(response);
    }

    /// <summary>
    /// Serves original or transcoded audio:
    /// - Original or already-cached transcode: exact Content-Length + HTTP 206 byte ranges.
    /// - Cold transcode (initial open / no Range / Range: bytes=0-): live-streams chunks immediately
    ///   (with X-Accel-Buffering: no for reverse proxies) while populating the server cache in parallel.
    /// - Mid-song byte range during an active cold transcode (or wait=1): waits briefly for the shared
    ///   transcode job to finish, then serves exact HTTP 206 Partial Content.
    /// </summary>
    [HttpGet("audio/{itemId:guid}")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status206PartialContent)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public async Task<IActionResult> StreamAudio(
        [FromRoute] Guid itemId,
        [FromQuery] string? codec = "original",
        [FromQuery] int? bitrate = null,
        [FromQuery] bool? wait = null,
        CancellationToken cancellationToken = default)
    {
        if (!TryGetAuthenticatedUserId(out var userId))
        {
            return Unauthorized();
        }

        var user = _userManager.GetUserById(userId);
        if (user is null)
        {
            return Unauthorized();
        }

        if (_libraryManager.GetItemById(itemId) is not Audio audio || !audio.IsVisible(user))
        {
            return NotFound();
        }

        var sourcePath = audio.Path;
        if (string.IsNullOrWhiteSpace(sourcePath) || !System.IO.File.Exists(sourcePath))
        {
            return NotFound();
        }

        var cfg = Plugin.Instance?.Configuration;
        bool wantTranscode = !string.IsNullOrWhiteSpace(codec)
            && !string.Equals(codec, "original", StringComparison.OrdinalIgnoreCase)
            && (cfg?.EnableTranscodeCache ?? true);

        if (wantTranscode)
        {
            int targetBitrate = bitrate ?? cfg?.DefaultTranscodeBitrateKbps ?? 192;

            // Fast path: already cached on disk -> exact Content-Length & HTTP 206 seeking.
            var cached = _transcodeService.TryGetCachedTranscode(audio.Id, codec!, targetBitrate);
            if (cached is not null)
            {
                Response.Headers.CacheControl = "private, max-age=31536000, immutable";
                Response.Headers["X-Powerfin-Stream"] = "cached";
                return PhysicalFile(cached.Value.FilePath, cached.Value.MimeType, enableRangeProcessing: true);
            }

            var session = _transcodeService.GetOrStartLiveTranscode(audio.Id, sourcePath, codec!, targetBitrate);
            if (session is null)
            {
                cached = _transcodeService.TryGetCachedTranscode(audio.Id, codec!, targetBitrate);
                if (cached is not null)
                {
                    Response.Headers.CacheControl = "private, max-age=31536000, immutable";
                    Response.Headers["X-Powerfin-Stream"] = "cached";
                    return PhysicalFile(cached.Value.FilePath, cached.Value.MimeType, enableRangeProcessing: true);
                }
            }
            else
            {
                bool requiresSeekableFile = wait == true || RequiresSeekableRange(Request.Headers.Range.ToString());
                if (requiresSeekableFile)
                {
                    bool ready = await session.WaitForCacheReadyAsync(cancellationToken).ConfigureAwait(false);
                    if (ready)
                    {
                        cached = _transcodeService.TryGetCachedTranscode(audio.Id, codec!, targetBitrate);
                        if (cached is not null)
                        {
                            Response.Headers.CacheControl = "private, max-age=31536000, immutable";
                            Response.Headers["X-Powerfin-Stream"] = "cached";
                            return PhysicalFile(cached.Value.FilePath, cached.Value.MimeType, enableRangeProcessing: true);
                        }
                    }
                }
                else
                {
                    session.AcquireReader();
                    try
                    {
                        bool hasBytes = await session.WaitForFirstBytesAsync(cancellationToken).ConfigureAwait(false);
                        if (hasBytes)
                        {
                            // Disable ASP.NET Core and reverse-proxy (nginx/Caddy) buffering so
                            // live audio frames reach mobile clients immediately.
                            HttpContext.Features.Get<IHttpResponseBodyFeature>()?.DisableBuffering();
                            Response.StatusCode = StatusCodes.Status200OK;
                            Response.ContentType = session.MimeType;
                            Response.Headers["Accept-Ranges"] = "none";
                            Response.Headers["X-Accel-Buffering"] = "no";
                            Response.Headers.CacheControl = "no-cache, no-transform";
                            Response.Headers["X-Powerfin-Stream"] = "live";

                            await session.CopyLiveStreamToAsync(Response.Body, cancellationToken).ConfigureAwait(false);
                            return new EmptyResult();
                        }
                    }
                    catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
                    {
                        // Client closed early (e.g. track skip); shared producer finishes caching cleanly.
                        return new EmptyResult();
                    }
                    finally
                    {
                        session.ReleaseReader();
                    }
                }
            }
        }

        var ext = Path.GetExtension(sourcePath).TrimStart('.');
        var mimeType = PowerfinIndexService.ResolveAudioMimeType(ext);
        Response.Headers.CacheControl = "private, max-age=86400";
        Response.Headers["X-Powerfin-Stream"] = "original";
        return PhysicalFile(sourcePath, mimeType, enableRangeProcessing: true);
    }

    /// <summary>
    /// Returns true only when the client explicitly requested a non-zero offset, suffix range,
    /// or finite slice (e.g. seek request). Empty Range or open-ended "bytes=0-" (sent by FFmpeg/Poweramp
    /// on fresh stream opens) returns false so live streaming starts immediately.
    /// </summary>
    private static bool RequiresSeekableRange(string? rangeHeader)
    {
        if (string.IsNullOrWhiteSpace(rangeHeader))
        {
            return false;
        }

        if (!rangeHeader.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        var spec = rangeHeader.Substring("bytes=".Length).Split(',')[0].Trim();
        return !string.Equals(spec, "0-", StringComparison.Ordinal);
    }

    private bool TryGetAuthenticatedUserId(out Guid userId)
    {
        var raw = User.FindFirstValue("Jellyfin-UserId")
            ?? User.FindFirstValue(ClaimTypes.NameIdentifier);

        return Guid.TryParse(raw, out userId);
    }
}
