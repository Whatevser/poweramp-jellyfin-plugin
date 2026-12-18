using System.Globalization;
using System.Security.Claims;
using Jellyfin.Plugin.Powerfin.Models;
using Jellyfin.Plugin.Powerfin.Services;
using MediaBrowser.Controller.Entities.Audio;
using MediaBrowser.Controller.Library;
using MediaBrowser.Model.Entities;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;

namespace Jellyfin.Plugin.Powerfin.Api;

/// <summary>
/// Authenticated Powerfin API endpoints hosted directly inside Jellyfin 12.x.
/// </summary>
[ApiController]
[Route("Powerfin")]
[Authorize]
public sealed class PowerfinController : ControllerBase
{
    private readonly ILibraryManager _libraryManager;
    private readonly IUserManager _userManager;
    private readonly IUserDataManager _userDataManager;
    private readonly PowerfinIndexService _indexService;
    private readonly WaveformAndTranscodeService _mediaService;

    public PowerfinController(
        ILibraryManager libraryManager,
        IUserManager userManager,
        IUserDataManager userDataManager,
        PowerfinIndexService indexService,
        WaveformAndTranscodeService mediaService)
    {
        _libraryManager = libraryManager;
        _userManager = userManager;
        _userDataManager = userDataManager;
        _indexService = indexService;
        _mediaService = mediaService;
    }

    /// <summary>
    /// Capability discovery endpoint used by the Android app to enable Enhanced Plugin Mode.
    /// </summary>
    [HttpGet("ping")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    public ActionResult<PowerfinPingResponse> Ping()
    {
        var cfg = Plugin.Instance?.Configuration;
        return Ok(new PowerfinPingResponse
        {
            Version = Plugin.Instance?.Version.ToString() ?? "1.0.0",
            WaveformsEnabled = cfg?.EnableWaveformExtraction ?? true,
            TranscodeCacheEnabled = cfg?.EnableTranscodeCache ?? true,
            DefaultTranscodeCodec = cfg?.DefaultTranscodeCodec ?? "opus",
            DefaultTranscodeBitrateKbps = cfg?.DefaultTranscodeBitrateKbps ?? 192
        });
    }

    /// <summary>
    /// Fast full or delta music catalog sync scoped strictly to the authenticated Jellyfin user
    /// (and optionally a specific Jellyfin library/folder via <paramref name="parentId"/>).
    /// </summary>
    [HttpGet("sync")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status401Unauthorized)]
    public ActionResult<PowerfinSyncResponse> Sync(
        [FromQuery] string? since,
        [FromQuery] Guid? parentId = null)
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

        var response = _indexService.BuildDeltaSync(userId, sinceUtc, parentId);
        return Ok(response);
    }

    /// <summary>
    /// Serves original or deterministically cached transcoded audio with guaranteed HTTP 206 byte ranges
    /// and accurate audio/* MIME types, bypassing Jellyfin stream endpoint regressions.
    /// </summary>
    [HttpGet("audio/{itemId:guid}")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status206PartialContent)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public async Task<IActionResult> StreamAudio(
        [FromRoute] Guid itemId,
        [FromQuery] string? codec = "original",
        [FromQuery] int? bitrate = null,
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
            var transcoded = await _mediaService.GetOrCreateTranscodeAsync(
                audio.Id,
                sourcePath,
                codec!,
                targetBitrate,
                cancellationToken).ConfigureAwait(false);

            if (transcoded is not null)
            {
                Response.Headers.CacheControl = "private, max-age=31536000, immutable";
                return PhysicalFile(transcoded.Value.FilePath, transcoded.Value.MimeType, enableRangeProcessing: true);
            }
        }

        var ext = Path.GetExtension(sourcePath).TrimStart('.');
        var mimeType = PowerfinIndexService.ResolveAudioMimeType(ext);
        Response.Headers.CacheControl = "private, max-age=86400";
        return PhysicalFile(sourcePath, mimeType, enableRangeProcessing: true);
    }

    /// <summary>
    /// Returns raw 400-byte little-endian float32 waveform peaks for Poweramp's COLUMN_TRACK_WAVE.
    /// </summary>
    [HttpGet("waveform/{itemId:guid}")]
    public async Task<IActionResult> GetWaveform([FromRoute] Guid itemId, CancellationToken cancellationToken)
    {
        if (!TryGetAuthenticatedUserId(out var userId))
        {
            return Unauthorized();
        }

        var user = _userManager.GetUserById(userId);
        if (user is null || _libraryManager.GetItemById(itemId) is not Audio audio || !audio.IsVisible(user))
        {
            return NotFound();
        }

        if (string.IsNullOrWhiteSpace(audio.Path))
        {
            return NotFound();
        }

        var waveBytes = await _mediaService.GetOrComputeWaveformAsync(audio.Id, audio.Path, cancellationToken)
            .ConfigureAwait(false);

        if (waveBytes is null)
        {
            return NotFound();
        }

        return File(waveBytes, "application/octet-stream");
    }

    /// <summary>
    /// Returns sidecar .lrc or plain .txt lyrics next to the audio file when available.
    /// </summary>
    [HttpGet("lyrics/{itemId:guid}")]
    public async Task<ActionResult<PowerfinLyricsResponse>> GetLyrics([FromRoute] Guid itemId, CancellationToken cancellationToken)
    {
        if (!TryGetAuthenticatedUserId(out var userId))
        {
            return Unauthorized();
        }

        var user = _userManager.GetUserById(userId);
        if (user is null || _libraryManager.GetItemById(itemId) is not Audio audio || !audio.IsVisible(user))
        {
            return NotFound();
        }

        if (string.IsNullOrWhiteSpace(audio.Path))
        {
            return NotFound();
        }

        var lrcPath = Path.ChangeExtension(audio.Path, ".lrc");
        if (System.IO.File.Exists(lrcPath))
        {
            var text = await System.IO.File.ReadAllTextAsync(lrcPath, cancellationToken).ConfigureAwait(false);
            return Ok(new PowerfinLyricsResponse
            {
                ItemId = audio.Id.ToString("N"),
                Format = "lrc",
                Content = text
            });
        }

        var txtPath = Path.ChangeExtension(audio.Path, ".txt");
        if (System.IO.File.Exists(txtPath))
        {
            var text = await System.IO.File.ReadAllTextAsync(txtPath, cancellationToken).ConfigureAwait(false);
            return Ok(new PowerfinLyricsResponse
            {
                ItemId = audio.Id.ToString("N"),
                Format = "txt",
                Content = text
            });
        }

        return NotFound();
    }

    /// <summary>
    /// Writes Poweramp play counts and favorite state directly into Jellyfin's user database.
    /// </summary>
    [HttpPost("scrobble")]
    public IActionResult Scrobble([FromBody] PowerfinScrobbleRequest request)
    {
        if (!TryGetAuthenticatedUserId(out var userId))
        {
            return Unauthorized();
        }

        var user = _userManager.GetUserById(userId);
        if (user is null || !Guid.TryParse(request.ItemId, out var itemGuid))
        {
            return BadRequest();
        }

        if (_libraryManager.GetItemById(itemGuid) is not Audio audio || !audio.IsVisible(user))
        {
            return NotFound();
        }

        var userData = _userDataManager.GetUserData(user, audio);
        if (userData is null)
        {
            return NotFound();
        }

        if (request.MarkPlayed == true)
        {
            userData.Played = true;
            userData.PlayCount += 1;
            userData.LastPlayedDate = request.PlayedAtEpochMs.HasValue
                ? DateTimeOffset.FromUnixTimeMilliseconds(request.PlayedAtEpochMs.Value).UtcDateTime
                : DateTime.UtcNow;
        }

        if (request.IsFavorite.HasValue)
        {
            userData.IsFavorite = request.IsFavorite.Value;
        }

        _userDataManager.SaveUserData(
            user,
            audio,
            userData,
            UserDataSaveReason.PlaybackFinished,
            CancellationToken.None);

        return NoContent();
    }

    private bool TryGetAuthenticatedUserId(out Guid userId)
    {
        var raw = User.FindFirstValue("Jellyfin-UserId")
            ?? User.FindFirstValue(ClaimTypes.NameIdentifier);

        return Guid.TryParse(raw, out userId);
    }
}
