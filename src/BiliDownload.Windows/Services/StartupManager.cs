using BiliDownload.Core;
using Microsoft.Win32;

namespace BiliDownload_Windows.Services;

public static class StartupManager
{
    private const string RunSubKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ApprovedSubKey = @"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run";

    public static bool IsEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunSubKey, writable: false);
            return key?.GetValue(StartupLaunch.RegistryValueName) is string value && !string.IsNullOrWhiteSpace(value);
        }
        catch
        {
            return false;
        }
    }

    public static bool IsDisabledByTaskManager()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(ApprovedSubKey, writable: false);
            if (key?.GetValue(StartupLaunch.RegistryValueName) is byte[] bytes && bytes.Length > 0)
            {
                return bytes[0] != 0x02 && bytes[0] != 0x06;
            }
        }
        catch { }
        return false;
    }

    public static void SetEnabled(bool enabled)
    {
        if (!enabled)
        {
            Remove();
            return;
        }

        var exe = StartupLaunch.ResolveExecutablePath(Environment.ProcessPath, File.Exists);
        if (string.IsNullOrWhiteSpace(exe))
            throw new BiliException("无法定位当前程序路径，暂时无法设置开机启动。");

        using var key = Registry.CurrentUser.CreateSubKey(RunSubKey);
        key.SetValue(StartupLaunch.RegistryValueName, StartupLaunch.BuildRunCommand(exe), RegistryValueKind.String);

        try
        {
            using var approved = Registry.CurrentUser.OpenSubKey(ApprovedSubKey, writable: true);
            approved?.DeleteValue(StartupLaunch.RegistryValueName, throwOnMissingValue: false);
        }
        catch { }
    }

    public static void Remove()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunSubKey, writable: true);
            key?.DeleteValue(StartupLaunch.RegistryValueName, throwOnMissingValue: false);
        }
        catch { }

        try
        {
            using var approved = Registry.CurrentUser.OpenSubKey(ApprovedSubKey, writable: true);
            approved?.DeleteValue(StartupLaunch.RegistryValueName, throwOnMissingValue: false);
        }
        catch { }
    }
}
