using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using QRCoder;
using System.Runtime.InteropServices.WindowsRuntime;
using Windows.Storage.Streams;

namespace BiliDownload_Windows.Services;

public static class NeteaseLoginFlow
{
    public static async Task<LoginResult> ShowAsync(XamlRoot root)
    {
        var generation = App.Services.Netease.SessionGeneration;
        bool Current() => !App.Main.IsExiting && generation == App.Services.Netease.SessionGeneration;
        try
        {
            // QR endpoints set cookies during polling, even before the dialog accepts the result.
            using var candidate = new NeteaseClient(App.IsAutomationTest ? new AutomationHttpHandler() : null,
                () => App.Services.Settings.EffectiveNetwork);
            while (true)
            {
                var login = await candidate.CreateQrLoginAsync();
                if (!Current()) return new(LoginOutcome.Canceled);
                using var generator = new QRCodeGenerator();
                using var data = generator.CreateQrCode(login.Content, QRCodeGenerator.ECCLevel.M);
                using var code = new PngByteQRCode(data);
                using var stream = new InMemoryRandomAccessStream();
                await stream.WriteAsync(code.GetGraphic(10).AsBuffer());
                stream.Seek(0);
                var bitmap = new BitmapImage();
                await bitmap.SetSourceAsync(stream);
                var status = new TextBlock { Text = "请使用网易云音乐 App 扫码登录。", TextWrapping = TextWrapping.Wrap };
                var panel = new StackPanel { Spacing = 16 };
                panel.Children.Add(new Image { Source = bitmap, Width = 240, Height = 240 });
                panel.Children.Add(status);
                var dialog = new ContentDialog
                {
                    Title = "扫码登录网易云音乐",
                    Content = panel,
                    PrimaryButtonText = "刷新二维码",
                    SecondaryButtonText = "改用网页登录",
                    CloseButtonText = "关闭",
                    DefaultButton = ContentDialogButton.Close,
                    XamlRoot = root,
                };
                using var cancel = new CancellationTokenSource();
                var closing = false;
                NeteaseQrPoll? confirmed = null;
                string? webLoginReason = null;
                async Task PollAsync()
                {
                    try
                    {
                        while (true)
                        {
                            await Task.Delay(2000, cancel.Token);
                            var result = await candidate.PollQrLoginAsync(login.Key, cancel.Token);
                            cancel.Token.ThrowIfCancellationRequested();
                            if (!Current()) { dialog.Hide(); return; }
                            switch (result.State)
                            {
                                case NeteaseQrState.Scanned:
                                    status.Text = "已扫码，请在手机上确认登录。";
                                    break;
                                case NeteaseQrState.Confirmed:
                                    confirmed = result;
                                    dialog.Hide();
                                    return;
                                case NeteaseQrState.Expired:
                                    status.Text = "二维码已过期，请刷新二维码。";
                                    return;
                                case NeteaseQrState.WebLoginRequired:
                                    webLoginReason = result.Message;
                                    dialog.Hide();
                                    return;
                                case NeteaseQrState.Failed:
                                    status.Text = string.IsNullOrEmpty(result.Message) ? "登录验证失败，请刷新二维码。" : result.Message;
                                    return;
                            }
                        }
                    }
                    catch (OperationCanceledException) when (cancel.IsCancellationRequested)
                    {
                        if (!closing) status.Text = "二维码已过期，请刷新二维码。";
                    }
                    catch (BiliException ex) { if (!cancel.IsCancellationRequested) status.Text = ex.Message; }
                    catch (Exception) { if (!cancel.IsCancellationRequested) status.Text = "登录验证失败，请刷新二维码。"; }
                }
                Task polling = Task.CompletedTask;
                dialog.Opened += (_, _) =>
                {
                    if (!Current()) { dialog.Hide(); return; }
                    cancel.CancelAfter(TimeSpan.FromMinutes(2));
                    polling = PollAsync();
                };
                dialog.Closing += (_, _) => { closing = true; cancel.Cancel(); };
                ContentDialogResult dialogResult;
                try { dialogResult = await DialogCoordinator.ShowAsync(dialog); }
                finally
                {
                    cancel.Cancel();
                    await polling;
                }
                if (!Current()) return new(LoginOutcome.Canceled);
                if (confirmed is { } poll)
                {
                    if (poll.CookieHeader is not { } cookie) return new LoginResult(LoginOutcome.Failed, "登录成功但未获取到会话信息，请重试。");
                    App.Services.SaveNeteaseSession(cookie, poll.Nickname, poll.UserId);
                    return new LoginResult(LoginOutcome.Success, "网易云音乐登录成功，可返回重试。");
                }
                if (webLoginReason != null || dialogResult == ContentDialogResult.Secondary)
                    return await WebLoginWindow.ShowAsync(WebLoginPlatform.Netease, webLoginReason);
                if (dialogResult != ContentDialogResult.Primary) return new LoginResult(LoginOutcome.Canceled, "已取消网易云音乐登录。");
            }
        }
        catch (BiliException ex) when (ex.Kind == BiliErrorKind.NeteaseWebLoginRequired)
        {
            if (!Current()) return new(LoginOutcome.Canceled);
            return await WebLoginWindow.ShowAsync(WebLoginPlatform.Netease, ex.Message);
        }
        catch (Exception ex)
        {
            return new LoginResult(LoginOutcome.Failed, ex is BiliException ? ex.Message : "无法生成登录二维码，请检查网络后重试。");
        }
    }
}
