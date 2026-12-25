using System.Collections.Concurrent;
using Jellyfin.Data.Enums;
using Jellyfin.Plugin.Powerfin.Models;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Audio;
using MediaBrowser.Controller.Library;
using MediaBrowser.Model.Entities;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Services;

/// <summary>
/// Tracks library audio changes in memory so Powerfin Android clients receive
/// sub-second delta sync responses without heavy paginated EF Core scans.
/// </summary>
public sealed class PowerfinIndexService
{
    private readonly ILibraryManager _libraryManager;
    private readonly IUserManager _userManager;
    private readonly IUserDataManager _userDataManager;
    private readonly TranscodeCacheService _transcodeCache;
    private readonly ILogger<PowerfinIndexService> _logger;

    private readonly DateTime _serverStartedUtc = DateTime.UtcNow;
    private readonly ConcurrentDictionary<Guid, DateTime> _deletedSince = new();

    public PowerfinIndexService(
        ILibraryManager libraryManager,
        IUserManager userManager,
        IUserDataManager userDataManager,
        TranscodeCacheService transcodeCache,
        ILogger<PowerfinIndexService> logger)
    {
        _libraryManager = libraryManager;
        _userManager = userManager;
        _userDataManager = userDataManager;
        _transcodeCache = transcodeCache;
        _logger = logger;
    }

    public void OnItemAddedOrUpdated(BaseItem item)
    {
        if (item is Audio)
        {
            _deletedSince.TryRemove(item.Id, out _);
        }
    }

    public void OnItemRemoved(BaseItem item)
    {
        if (item is Audio)
        {
            _deletedSince[item.Id] = DateTime.UtcNow;
            var removed = _transcodeCache.DeleteTranscodesForItem(item.Id);
            if (removed > 0)
            {
                _logger.LogInformation("Powerfin cleaned {Count} server transcode cache file(s) for removed item {ItemId}.", removed, item.Id);
            }
        }
    }

    public PowerfinSyncResponse BuildDeltaSync(Guid userId, DateTime? sinceUtc)
    {
        var user = _userManager.GetUserById(userId);
        var query = new InternalItemsQuery(user)
        {
            IncludeItemTypes = [BaseItemKind.Audio],
            Recursive = true
        };

        var allAudio = _libraryManager.GetItemList(query);
        var nowUtc = DateTime.UtcNow;
        // _deletedSince is tracked in memory; if Jellyfin restarted since the client's last cursor,
        // automatically return a full snapshot so clients reconcile and purge deleted tracks reliably.
        bool isFull = sinceUtc is null || sinceUtc.Value < _serverStartedUtc;
        var tracks = new List<PowerfinTrackDto>(isFull ? allAudio.Count : 64);

        foreach (var baseItem in allAudio)
        {
            if (baseItem is not Audio audio)
            {
                continue;
            }

            var modifiedUtc = NormalizeUtc(audio.DateModified);
            var createdUtc = NormalizeUtc(audio.DateCreated);
            var savedUtc = NormalizeUtc(audio.DateLastSaved);
            var effectiveModified = modifiedUtc;
            if (createdUtc > effectiveModified)
            {
                effectiveModified = createdUtc;
            }

            if (savedUtc > effectiveModified)
            {
                effectiveModified = savedUtc;
            }

            var userData = user is not null ? _userDataManager.GetUserData(user, audio) : null;
            var lastPlayedUtc = userData?.LastPlayedDate is DateTime played
                ? NormalizeUtc(played)
                : (DateTime?)null;
            if (lastPlayedUtc > effectiveModified)
            {
                effectiveModified = lastPlayedUtc.Value;
            }

            if (!isFull && effectiveModified <= sinceUtc!.Value)
            {
                continue;
            }

            tracks.Add(MapAudio(
                audio,
                userData?.IsFavorite ?? false,
                userData?.PlayCount ?? 0,
                effectiveModified));
        }

        var deleted = isFull
            ? new List<string>()
            : _deletedSince
                .Where(kv => kv.Value > sinceUtc!.Value)
                .Select(kv => kv.Key.ToString("N"))
                .ToList();

        return new PowerfinSyncResponse
        {
            ServerCursorUtc = nowUtc.ToString("O"),
            FullSync = isFull,
            TotalIndexed = allAudio.Count,
            Tracks = tracks,
            DeletedIds = deleted
        };
    }

    private static DateTime NormalizeUtc(DateTime value)
        => value.Kind == DateTimeKind.Utc ? value : value.ToUniversalTime();

    private PowerfinTrackDto MapAudio(Audio audio, bool isFavorite, int playCount, DateTime effectiveModifiedUtc)
    {
        var path = audio.Path ?? string.Empty;
        long sizeBytes = 0;
        if (!string.IsNullOrWhiteSpace(path))
        {
            try
            {
                var fi = new FileInfo(path);
                if (fi.Exists)
                {
                    sizeBytes = fi.Length;
                }
            }
            catch
            {
                // Keep 0 if storage mount is temporarily unavailable.
            }
        }

        var ext = Path.GetExtension(path).TrimStart('.').ToLowerInvariant();
        if (string.IsNullOrWhiteSpace(ext))
        {
            ext = (audio.Container ?? "mp3").ToLowerInvariant();
        }

        var albumEntity = audio.AlbumEntity;
        var albumId = albumEntity is not null && albumEntity.Id != Guid.Empty
            ? albumEntity.Id
            : audio.ParentId;
        var primaryArtist = audio.Artists.FirstOrDefault()
            ?? audio.AlbumArtists.FirstOrDefault()
            ?? "Unknown Artist";
        var albumArtist = audio.AlbumArtists.FirstOrDefault() ?? primaryArtist;

        var hasLyrics = audio.HasLyrics == true
            || audio.LyricFiles.Count > 0
            || audio.GetMediaStreams().Any(s => s.Type == MediaStreamType.Lyric)
            || (!string.IsNullOrWhiteSpace(path) && File.Exists(Path.ChangeExtension(path, ".lrc")));

        return new PowerfinTrackDto
        {
            Id = audio.Id.ToString("N"),
            Title = string.IsNullOrWhiteSpace(audio.Name) ? Path.GetFileNameWithoutExtension(path) : audio.Name,
            Artist = primaryArtist,
            AlbumArtist = albumArtist,
            Album = string.IsNullOrWhiteSpace(audio.Album) ? "Unknown Album" : audio.Album,
            AlbumId = albumId != Guid.Empty ? albumId.ToString("N") : audio.Id.ToString("N"),
            Genre = audio.Genres.FirstOrDefault() ?? string.Empty,
            TrackNumber = audio.IndexNumber ?? 0,
            DiscNumber = audio.ParentIndexNumber ?? 1,
            Year = audio.ProductionYear ?? 0,
            DurationMs = (audio.RunTimeTicks ?? 0) / TimeSpan.TicksPerMillisecond,
            Bitrate = audio.TotalBitrate ?? 0,
            SizeBytes = sizeBytes,
            Container = ext,
            MimeType = ResolveAudioMimeType(ext),
            FileName = !string.IsNullOrWhiteSpace(path) ? Path.GetFileName(path) : $"{audio.Id:N}.{ext}",
            IsFavorite = isFavorite,
            PlayCount = playCount,
            HasCover = audio.HasImage(ImageType.Primary)
                || albumEntity?.HasImage(ImageType.Primary) == true
                || (albumId != Guid.Empty && _libraryManager.GetItemById(albumId)?.HasImage(ImageType.Primary) == true),
            HasLyrics = hasLyrics,
            ModifiedEpochMs = new DateTimeOffset(effectiveModifiedUtc).ToUnixTimeMilliseconds()
        };
    }

    public static string ResolveAudioMimeType(string ext) => ext.ToLowerInvariant() switch
    {
        "flac" => "audio/flac",
        "mp3" => "audio/mpeg",
        "m4a" or "aac" or "mp4" => "audio/mp4",
        "opus" or "ogg" or "oga" => "audio/ogg",
        "wav" => "audio/wav",
        "wv" => "audio/x-wavpack",
        "ape" => "audio/x-ape",
        "alac" => "audio/mp4",
        "wma" => "audio/x-ms-wma",
        "dsf" or "dff" => "audio/dsd",
        _ => "audio/mpeg"
    };
}

/// <summary>
/// Connects Jellyfin's ILibraryManager change events into PowerfinIndexService cleanly across startup/shutdown.
/// </summary>
public sealed class PowerfinIndexHostedService : IHostedService
{
    private readonly ILibraryManager _libraryManager;
    private readonly PowerfinIndexService _indexService;
    private readonly ILogger<PowerfinIndexHostedService> _logger;

    public PowerfinIndexHostedService(
        ILibraryManager libraryManager,
        PowerfinIndexService indexService,
        ILogger<PowerfinIndexHostedService> logger)
    {
        _libraryManager = libraryManager;
        _indexService = indexService;
        _logger = logger;
    }

    public Task StartAsync(CancellationToken cancellationToken)
    {
        _libraryManager.ItemAdded += OnItemChanged;
        _libraryManager.ItemUpdated += OnItemChanged;
        _libraryManager.ItemRemoved += OnItemRemoved;
        _logger.LogInformation("Powerfin Bridge library event hooks registered.");
        return Task.CompletedTask;
    }

    public Task StopAsync(CancellationToken cancellationToken)
    {
        _libraryManager.ItemAdded -= OnItemChanged;
        _libraryManager.ItemUpdated -= OnItemChanged;
        _libraryManager.ItemRemoved -= OnItemRemoved;
        return Task.CompletedTask;
    }

    private void OnItemChanged(object? sender, ItemChangeEventArgs e)
        => _indexService.OnItemAddedOrUpdated(e.Item);

    private void OnItemRemoved(object? sender, ItemChangeEventArgs e)
        => _indexService.OnItemRemoved(e.Item);
}
