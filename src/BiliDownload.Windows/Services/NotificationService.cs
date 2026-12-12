using BiliDownload.Core;
using Microsoft.Windows.AppNotifications;
using System.Xml.Linq;

namespace BiliDownload_Windows.Services;

public sealed class NotificationService : IDisposable
{
    private bool registered;
    private Action<Guid>? onActivate;
    private AppNotificationManager? manager;
    public bool IsRegistered => registered;
    public string Status { get; private set; } = "系统通知尚未初始化";
    public void Register(Action<Guid> activate)
    {
        if (registered) return;
        try
        {
            if (!AppNotificationManager.IsSupported()) { Status = "系统通知不支持管理员方式运行，请以普通权限启动应用。"; return; }
            NotificationProtocol.Register();
            manager = AppNotificationManager.Default;
            onActivate = activate;
            manager.NotificationInvoked += OnNotificationInvoked;
            manager.Register();
            registered = true; RefreshStatus();
        }
        catch (Exception ex) {
            Dispose();
            if (App.IsAutomationTest) File.WriteAllText(Path.Combine(AppContext.BaseDirectory, "qa-notification-error.txt"), ex.ToString());
            Status = "系统通知注册失败，请以普通权限启动应用；仍可从托盘打开并粘贴链接。";
        }
    }
    private void OnNotificationInvoked(AppNotificationManager sender, AppNotificationActivatedEventArgs e)
    {
        if (e.Arguments.TryGetValue("request", out var value) && Guid.TryParse(value, out var id)) onActivate?.Invoke(id);
    }

    public void RefreshStatus()
    {
        if (!registered) return;
        try { Status = AppNotificationManager.Default.Setting == AppNotificationSetting.Enabled ? "系统通知可用" :
            "Windows 已关闭此应用的通知，请在系统通知设置中启用。"; }
        catch (Exception) { Status = "暂时无法读取系统通知状态。"; }
    }
    public void Show(ClipboardRequest request)
    {
        if (!registered) return;
        try
        {
            // Protocol activation restores the app even after exit; the unguessable ID resolves only a local, unconsumed snapshot.
            var payload = new XElement("toast", new XAttribute("activationType", "protocol"),
                new XAttribute("launch", ClipboardActivation.Create(NotificationProtocol.Scheme, request.Id)),
                new XElement("visual", new XElement("binding", new XAttribute("template", "ToastGeneric"),
                    new XElement("text", "检测到可下载链接"), new XElement("text", "点击打开 BiliDownload，按你的设置下载或选择内容。"))));
            var notification = new AppNotification(payload.ToString());
            notification.Tag = request.Id.ToString("N"); notification.Group = "clipboard";
            notification.Expiration = request.CreatedAt.AddHours(24);
            AppNotificationManager.Default.Show(notification); RefreshStatus();
        }
        catch (Exception) { Status = "系统通知发送失败，可从托盘打开应用查看链接。"; }
    }
    public static async Task UninstallAsync()
    {
        NotificationProtocol.Unregister();
        try {
            AppNotificationManager.Default.Register();
            await AppNotificationManager.Default.RemoveAllAsync();
            AppNotificationManager.Default.UnregisterAll();
        } catch (Exception) { /* Uninstall must remain available when notifications are disabled. */ }
    }
    public void Dispose()
    {
        onActivate = null;
        if (manager == null) return;
        try { manager.NotificationInvoked -= OnNotificationInvoked; } catch (Exception) { }
        if (registered)
        {
            try { manager.Unregister(); } catch (Exception) { }
            registered = false;
        }
        manager = null;
    }
}
