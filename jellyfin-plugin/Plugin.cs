using System.Globalization;
using Jellyfin.Plugin.Powerfin.Configuration;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Model.Plugins;
using MediaBrowser.Model.Serialization;

namespace Jellyfin.Plugin.Powerfin;

/// <summary>
/// Powerfin Companion Plugin for Jellyfin 12.x.
/// Provides sub-second delta music sync and deterministic byte-range cached audio transcoding.
/// </summary>
public class Plugin : BasePlugin<PluginConfiguration>, IHasWebPages
{
    public static readonly Guid PluginId = Guid.Parse("d8f62a4b-9c31-4e72-b1a8-5e2c9f01a742");

    public Plugin(IApplicationPaths applicationPaths, IXmlSerializer xmlSerializer)
        : base(applicationPaths, xmlSerializer)
    {
        Instance = this;
    }

    public static Plugin? Instance { get; private set; }

    public override string Name => "Powerfin Bridge";

    public override Guid Id => PluginId;

    public override string Description =>
        "High-speed delta sync and deterministic byte-range cached audio transcoding for the Powerfin Android add-on.";

    public IEnumerable<PluginPageInfo> GetPages()
    {
        return new[]
        {
            new PluginPageInfo
            {
                Name = Name,
                EmbeddedResourcePath = string.Format(
                    CultureInfo.InvariantCulture,
                    "{0}.Configuration.configPage.html",
                    GetType().Namespace)
            }
        };
    }
}
