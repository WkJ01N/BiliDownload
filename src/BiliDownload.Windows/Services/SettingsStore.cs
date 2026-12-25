using BiliDownload.Core;
using System.Security;
using System.Text.Json;

namespace BiliDownload_Windows.Services;

internal enum SettingsLoadState { Missing, Loaded, Corrupt, Unavailable }

internal sealed class SettingsStore(string path)
{
    public SettingsLoadState State { get; private set; }
    public string? Warning { get; private set; }
    public bool ClipboardMigrationNotice { get; private set; }
    public bool CanSaveAutomatically { get; private set; }
    private bool readOnly;

    public AppSettings Load(AppSettings defaults)
    {
        AppSettings settings;
        try
        {
            // File.Exists also returns false on access errors. Only a missing file is a first run.
            var stored = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(path));
            if (string.IsNullOrWhiteSpace(stored?.DownloadDirectory)) throw new JsonException();
            State = SettingsLoadState.Loaded;
            CanSaveAutomatically = true;
            ClipboardMigrationNotice = stored.ClipboardBehaviorVersion < 1;
            settings = stored with
            {
                Network = stored.Network?.RecoverStoredSettings(),
                ConcurrentDownloads = AppSettings.NormalizeConcurrentDownloads(stored.ConcurrentDownloads),
                TaskSpeedLimitKbPerSecond = AppSettings.NormalizeTaskSpeedLimit(stored.TaskSpeedLimitKbPerSecond),
                RecycleBinAutoDeleteDays = AppSettings.NormalizeRecycleBinAutoDeleteDays(stored.RecycleBinAutoDeleteDays)
            };
        }
        catch (FileNotFoundException)
        {
            State = SettingsLoadState.Missing;
            settings = defaults;
        }
        catch (JsonException)
        {
            State = SettingsLoadState.Corrupt;
            try
            {
                var backup = path + ".corrupt";
                if (File.Exists(backup)) backup += "." + Guid.NewGuid().ToString("N");
                File.Move(path, backup);
                Warning = $"设置文件损坏，原文件已保留为 {Path.GetFileName(backup)}。";
            }
            catch (Exception ex) when (IsFileError(ex))
            {
                readOnly = true;
                Warning = "设置文件损坏，无法备份。已保留原文件，请检查目录权限后重启。";
            }
            return TemporaryDefaults(defaults);
        }
        catch (Exception ex) when (IsFileError(ex))
        {
            State = SettingsLoadState.Unavailable;
            readOnly = true;
            Warning = "暂时无法读取设置，已暂停保存。请检查文件占用或权限后重启。";
            return TemporaryDefaults(defaults);
        }

        if (State == SettingsLoadState.Missing || ClipboardMigrationNotice)
        {
            settings = ClipboardPolicy.Migrate(settings);
            try { Save(settings); }
            catch (Exception ex) when (IsFileError(ex))
            {
                Warning = "无法保存初始设置，请检查目录权限或存储空间。";
            }
        }
        return settings;
    }

    // A failed read must not silently opt an existing user into clipboard monitoring.
    private static AppSettings TemporaryDefaults(AppSettings defaults) =>
        defaults with { MonitorClipboard = false, ClipboardBehaviorVersion = 1 };

    private static bool IsFileError(Exception ex) => ex is IOException or UnauthorizedAccessException or SecurityException;

    public void Save(AppSettings settings)
    {
        if (readOnly) throw new BiliException(Warning!);
        var temp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            File.WriteAllText(temp, JsonSerializer.Serialize(settings));
            // A first save must not overwrite a file restored by another process in the meantime.
            File.Move(temp, path, overwrite: CanSaveAutomatically);
            CanSaveAutomatically = true;
        }
        finally
        {
            try { File.Delete(temp); }
            catch (Exception ex) when (IsFileError(ex)) { }
        }
    }
}
