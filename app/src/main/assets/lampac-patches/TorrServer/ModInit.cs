using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using Shared;
using Shared.Models.AppConf;
using Shared.Models.Events;
using Shared.Models.Module;
using Shared.Models.Module.Interfaces;
using Shared.Services;
using Shared.Services.Utilities;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace TorrServer;

public class ModInit : IModuleLoaded
{
    #region static
    public static string modpath;
    public static ModuleConf conf;
    static readonly Serilog.ILogger Log = Serilog.Log.ForContext<ModInit>();

    static bool IsShutdown;

    public static string tspass = CrypTo.md5(DateTime.Now.ToBinary().ToString());

    public static string homedir;

    public static string tspath;

    public static Process tsprocess;
    #endregion

    #region loaded
    public void Loaded(InitspaceModel baseconf)
    {
        modpath = baseconf.path;

        updateConf();
        EventListener.UpdateInitFile += updateConf;

        foreach (var m in conf.limit_map)
            CoreInit.conf.WAF.limit_map.Insert(0, m);

        CoreInit.BaseModPathWhiteList.Add("/ts/");

        #region homedir
        homedir = Directory.GetCurrentDirectory();
        if (string.IsNullOrWhiteSpace(homedir) || homedir == "/")
            homedir = string.Empty;

        homedir = Path.Combine(homedir, "data", "ts");
        #endregion

        #region tspath
        if (Environment.OSVersion.Platform == PlatformID.Win32NT)
        {
            tspath = Path.Combine(homedir, "TorrServer-windows-amd64.exe");
        }
        else
        {
            tspath = Path.Combine(homedir, "TorrServer-linux");

            if (File.Exists(tspath))
                Bash.Comand($"chmod +x {tspath}");
        }

        if (!File.Exists(tspath))
        {
            Directory.CreateDirectory(homedir);
            string settingsPath = Path.Combine(homedir, "settings.json");
            if (!File.Exists(settingsPath))
                File.Copy($"{modpath}/settings.json", settingsPath, false);
        }
        #endregion

        #region gst-libs
        if (Environment.OSVersion.Platform == PlatformID.Win32NT)
        {
            string settingPath = Path.Combine(homedir, "settings.json");

            if (File.Exists(settingPath) && Directory.Exists(Path.Combine("module", "GStreamer", "gst-libs", "win-x86_64")))
            {
                try
                {
                    var settings = JsonConvert.DeserializeObject<JObject>(File.ReadAllText(settingPath));
                    if (!settings.ContainsKey("gst"))
                    {
                        settings.Add("gst", new JObject()
                        {
                            ["gstVersion"] = 1.28,
                            ["gstPath"] = Path.Combine(Directory.GetCurrentDirectory(), "module", "GStreamer", "gst-libs", "win-x86_64")
                        });

                        File.WriteAllText(settingPath, JsonConvert.SerializeObject(settings, Formatting.Indented));
                    }
                }
                catch { }
            }
        }
        #endregion

        Version.TryParse(
            conf.releases.Replace("MatriX.", "", StringComparison.Ordinal).Trim(),
            out Version targetVersion
        );

        File.WriteAllText(Path.Combine(homedir, "accs.db"), $"{{\"ts\":\"{tspass}\"}}");

        ThreadPool.QueueUserWorkItem(async _ =>
        {
            #region downloadUrl
            string downloadUrl;
            if (Environment.OSVersion.Platform == PlatformID.Win32NT)
            {
                downloadUrl = "https://github.com/YouROK/TorrServer/releases/latest/download/";
                if (conf.releases != "latest")
                    downloadUrl = $"https://github.com/YouROK/TorrServer/releases/download/{conf.releases}/";

                if (conf.releases == "latest" || targetVersion >= new Version(141, 10))
                {
                    downloadUrl += "TorrServer-gst-windows-amd64.exe";
                }
                else
                {
                    downloadUrl += "TorrServer-windows-amd64.exe";
                }
            }
            else
            {
                string uname = (await Bash.ComandAsync("uname -m")) ?? string.Empty;
                bool androidArm32Asset = System.Runtime.InteropServices.RuntimeInformation.ProcessArchitecture == System.Runtime.InteropServices.Architecture.Arm;
                string arch = System.Runtime.InteropServices.RuntimeInformation.ProcessArchitecture switch
{
    System.Runtime.InteropServices.Architecture.X64 => "amd64",
    System.Runtime.InteropServices.Architecture.X86 => "386",
    System.Runtime.InteropServices.Architecture.Arm64 => "arm64",
    System.Runtime.InteropServices.Architecture.Arm => uname.Contains("armv6") ? "arm5" : "arm7",
    _ => "amd64"
};

                downloadUrl = "https://github.com/YouROK/TorrServer/releases/latest/download/";
                if (conf.releases != "latest")
                    downloadUrl = $"https://github.com/YouROK/TorrServer/releases/download/{conf.releases}/";

                if (conf.releases == "latest" || targetVersion >= new Version(141, 10))
                {
                    if (arch is "amd64" or "arm64")
                        downloadUrl += $"TorrServer-gst-linux-{arch}";
                    else
                        downloadUrl += $"TorrServer-linux-{arch}";
                }
                else
                {
                    downloadUrl += $"TorrServer-linux-{arch}";
                }

                // The projector runs a 32-bit Android userspace on an ARMv8 kernel.
                // Use YouROK's Android ARMv7 build for supported MatriX releases;
                // /system and its Bionic linker are exposed inside this PRoot by pr-cli.
                if (androidArm32Asset &&
                    (conf.releases == "latest" || targetVersion >= new Version(141, 10)))
                {
                    downloadUrl = downloadUrl.Replace(
                        "TorrServer-linux-arm7",
                        "TorrServer-android-arm7",
                        StringComparison.Ordinal
                    );
                    Log.Information("TorrServer Android ARM32 asset selected: {Asset}", Path.GetFileName(downloadUrl));
                }
                Log.Information(
                    "TorrServer asset decision: process={Architecture}, kernel={Kernel}, release={Release}, asset={Asset}",
                    System.Runtime.InteropServices.RuntimeInformation.ProcessArchitecture,
                    uname,
                    conf.releases,
                    Path.GetFileName(downloadUrl)
                );
            }
            #endregion

            #region updatet/install
            async Task install()
            {
                try
                {
                    string assetMarkerPath = Path.Combine(homedir, ".lampa-torrserver-asset");
                    string installedAssetMarker = File.Exists(assetMarkerPath) ? File.ReadAllText(assetMarkerPath) : null;
                    string standardAssetUrl = downloadUrl.Replace("TorrServer-gst-linux-", "TorrServer-linux-", StringComparison.Ordinal);
                    string standardAssetName = Path.GetFileName(standardAssetUrl);
                    bool installedStandardFallback = !string.IsNullOrEmpty(installedAssetMarker) &&
                        installedAssetMarker.StartsWith(conf.releases + "|", StringComparison.OrdinalIgnoreCase) &&
                        installedAssetMarker.EndsWith(standardAssetName, StringComparison.Ordinal);
                    if (installedStandardFallback)
                        downloadUrl = standardAssetUrl;
                    string desiredAssetMarker = conf.releases + "|" + downloadUrl;
                    if (File.Exists(tspath) &&
                        !string.Equals(installedAssetMarker, desiredAssetMarker, StringComparison.Ordinal) &&
                        !installedStandardFallback)
                    {
                        File.Delete(tspath);
                    }

                    if (conf.releases == "latest")
                    {
                        var root = await Http.Get<JObject>("https://api.github.com/repos/YouROK/TorrServer/releases/latest");
                        if (root != null && root.ContainsKey("tag_name"))
                        {
                            string tagname = root.Value<string>("tag_name");
                            if (!string.IsNullOrEmpty(tagname))
                            {
                                if (!File.Exists($"{homedir}/tagname") || tagname != File.ReadAllText($"{homedir}/tagname"))
                                {
                                    if (File.Exists(tspath))
                                        File.Delete(tspath);

                                    File.WriteAllText($"{homedir}/tagname", tagname);
                                }
                            }
                        }
                    }

                    if (!File.Exists(tspath))
                    {
                        if (Environment.OSVersion.Platform == PlatformID.Win32NT)
                        {
                            tsprocess?.Dispose();
                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (success)
                            {
                                File.WriteAllText(assetMarkerPath, desiredAssetMarker);
                            }
                            else
                            {
                                File.Delete(tspath);
                            }
                        }
                        else
                        {
                            tsprocess?.Dispose();
                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (!success && Path.GetFileName(downloadUrl).StartsWith("TorrServer-gst-linux-", StringComparison.Ordinal))
                            {
                                string standardDownloadUrl = downloadUrl.Replace("TorrServer-gst-linux-", "TorrServer-linux-", StringComparison.Ordinal);
                                Log.Warning("TorrServer GStreamer download failed; trying standard asset: {Asset}", Path.GetFileName(standardDownloadUrl));
                                Bash.Comand($"rm -f {tspath}");
                                success = await Http.DownloadFile(standardDownloadUrl, tspath, timeoutSeconds: 200);
                                if (success)
                                {
                                    downloadUrl = standardDownloadUrl;
                                    desiredAssetMarker = conf.releases + "|" + downloadUrl;
                                }
                                else
                                {
                                    Log.Error("TorrServer standard fallback download failed: {Asset}", Path.GetFileName(standardDownloadUrl));
                                }
                            }
                            if (success)
                            {
                                Bash.Comand($"chmod +x {tspath}");
                                File.WriteAllText(assetMarkerPath, desiredAssetMarker);
                                Log.Information("TorrServer binary downloaded: {Asset}", Path.GetFileName(downloadUrl));
                            }
                            if (!success)
                            {
                                Log.Error("TorrServer binary download failed: {Asset}", Path.GetFileName(downloadUrl));
                                Bash.Comand($"rm -f {tspath}");
                            }
                        }
                    }
                }
                catch (System.Exception ex)
                {
                    Log.Error(ex, "CatchId={CatchId}", "id_h3zt61bu");
                }
            }

            await install();

            if (!File.Exists(tspath))
            {
                await Task.Delay(10_000);
                await install();
            }

            if (conf.checkfile)
            {
                var response = await Http.ResponseHeaders(downloadUrl, timeoutSeconds: 10, allowAutoRedirect: true);
                if (!File.Exists(tspath))
                {
                    Log.Error("TorrServer binary is missing after download attempts: {Asset}", Path.GetFileName(downloadUrl));
                }
                else if (response != null && response.Content.Headers.ContentLength.HasValue && new FileInfo(tspath).Length != response.Content.Headers.ContentLength.Value)
                {
                    File.Delete(tspath);
                    await Task.Delay(10_000);
                    await install();
                }
            }
            #endregion

            while (!IsShutdown && File.Exists(tspath))
            {
                if (!CoreInit.Win32NT)
                    await Bash.ComandAsync($"pkill -f ' -p {conf.tsport} '");

                try
                {
                    tsprocess = new Process();
                    tsprocess.StartInfo.UseShellExecute = false;
                    tsprocess.StartInfo.RedirectStandardOutput = true;
                    tsprocess.StartInfo.RedirectStandardError = true;
                    tsprocess.StartInfo.FileName = tspath;
                    tsprocess.StartInfo.Arguments = $"--httpauth -p {conf.tsport} -d \"{homedir}\"";

                    tsprocess.Start();

                    tsprocess.OutputDataReceived += (sender, args) => { };
                    tsprocess.ErrorDataReceived += (sender, args) =>
                    {
                        if (!string.IsNullOrWhiteSpace(args.Data))
                            Log.Error("TorrServer stderr: {Message}", args.Data);
                    };
                    tsprocess.BeginOutputReadLine();
                    tsprocess.BeginErrorReadLine();

                    await tsprocess.WaitForExitAsync();
                    Log.Warning("TorrServer process exited with code {ExitCode}", tsprocess.ExitCode);
                }
                catch (Exception ex)
                {
                    Log.Error(ex, "CatchId={CatchId}", "id_7p35pgty");
                }

                await Task.Delay(10_000);
            }
        });
    }
    #endregion

    #region Dispose
    public void Dispose()
    {
        try
        {
            IsShutdown = true;
            tsprocess?.Kill(true);
        }
        catch (System.Exception ex)
        {
            Log.Error(ex, "CatchId={CatchId}", "id_g06k67q3");
        }

        EventListener.UpdateInitFile -= updateConf;
    }
    #endregion

    void updateConf()
    {
        conf = ModuleInvoke.Init("TorrServer", new ModuleConf()
        {
            tsport = 9085,
            releases = "MatriX.135",
            defaultPasswd = "ts",
            checkfile = true,
            limit_map = new List<WafLimitRootMap>()
            {
                new("^/ts/", new WafLimitMap { limit = 50, second = 1 })
            }
        });
    }
}
