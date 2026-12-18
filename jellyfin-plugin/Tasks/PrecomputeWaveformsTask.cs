using Jellyfin.Data.Enums;
using Jellyfin.Plugin.Powerfin.Services;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Audio;
using MediaBrowser.Controller.Library;
using MediaBrowser.Model.Tasks;
using Microsoft.Extensions.Logging;

namespace Jellyfin.Plugin.Powerfin.Tasks;

/// <summary>
/// Jellyfin Scheduled Task that precomputes 100-bar Poweramp waveforms for audio tracks
/// so mobile clients display real seekbars immediately upon syncing.
/// </summary>
public sealed class PrecomputeWaveformsTask : IScheduledTask
{
    private readonly ILibraryManager _libraryManager;
    private readonly WaveformAndTranscodeService _mediaService;
    private readonly ILogger<PrecomputeWaveformsTask> _logger;

    public PrecomputeWaveformsTask(
        ILibraryManager libraryManager,
        WaveformAndTranscodeService mediaService,
        ILogger<PrecomputeWaveformsTask> logger)
    {
        _libraryManager = libraryManager;
        _mediaService = mediaService;
        _logger = logger;
    }

    public string Name => "Powerfin: Precompute Audio Waveforms";

    public string Key => "PowerfinPrecomputeWaveforms";

    public string Description =>
        "Generates cached 100-bar seekbar waveforms for Poweramp Track Provider clients.";

    public string Category => "Powerfin Bridge";

    public async Task ExecuteAsync(IProgress<double> progress, CancellationToken cancellationToken)
    {
        if (Plugin.Instance?.Configuration.EnableWaveformExtraction == false)
        {
            progress.Report(100);
            return;
        }

        var items = _libraryManager.GetItemList(new InternalItemsQuery
        {
            IncludeItemTypes = [BaseItemKind.Audio],
            IsRecursive = true
        });

        int total = items.Count;
        if (total == 0)
        {
            progress.Report(100);
            return;
        }

        int processed = 0;
        foreach (var item in items)
        {
            cancellationToken.ThrowIfCancellationRequested();

            if (item is Audio audio && !string.IsNullOrWhiteSpace(audio.Path))
            {
                try
                {
                    await _mediaService.GetOrComputeWaveformAsync(audio.Id, audio.Path, cancellationToken)
                        .ConfigureAwait(false);
                }
                catch (Exception ex) when (ex is not OperationCanceledException)
                {
                    _logger.LogDebug(ex, "Waveform extraction skipped for {Track}", audio.Name);
                }
            }

            processed++;
            progress.Report((double)processed / total * 100.0);
        }
    }

    public IEnumerable<TaskTriggerInfo> GetDefaultTriggers()
    {
        return new[]
        {
            new TaskTriggerInfo
            {
                Type = TaskTriggerInfoType.DailyTrigger,
                TimeOfDayTicks = TimeSpan.FromHours(3).Ticks
            }
        };
    }
}
