using Jellyfin.Plugin.Powerfin.Services;
using MediaBrowser.Controller;
using MediaBrowser.Controller.Plugins;
using Microsoft.Extensions.DependencyInjection;

namespace Jellyfin.Plugin.Powerfin;

/// <summary>
/// Registers Powerfin singletons and background library event hooks into Jellyfin's DI container.
/// </summary>
public class PluginServiceRegistrator : IPluginServiceRegistrator
{
    public void RegisterServices(IServiceCollection serviceCollection, IServerApplicationHost applicationHost)
    {
        serviceCollection.AddSingleton<WaveformAndTranscodeService>();
        serviceCollection.AddSingleton<PowerfinIndexService>();
        serviceCollection.AddHostedService<PowerfinIndexHostedService>();
    }
}
