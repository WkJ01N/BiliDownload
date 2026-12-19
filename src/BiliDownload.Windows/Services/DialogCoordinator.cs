using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Services;

public static class DialogCoordinator
{
    private static readonly SemaphoreSlim Gate = new(1);
    private static ContentDialog? active;
    public static bool IsActive => Gate.CurrentCount == 0;

    public static void DismissForExit()
    {
        try { active?.Hide(); }
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or InvalidOperationException) { }
    }

    public static async Task<ContentDialogResult> ShowAsync(ContentDialog dialog)
    {
        await Gate.WaitAsync();
        try
        {
            if (App.Main.IsExiting || dialog.XamlRoot?.Content is null or Microsoft.UI.Xaml.FrameworkElement { IsLoaded: false })
                return ContentDialogResult.None;
            active = dialog;
            return await dialog.ShowAsync();
        }
        catch (Exception) when (App.Main.IsExiting) { return ContentDialogResult.None; }
        finally { active = null; Gate.Release(); }
    }
    public static async Task WaitForIdleAsync() { await Gate.WaitAsync(); Gate.Release(); }
}
