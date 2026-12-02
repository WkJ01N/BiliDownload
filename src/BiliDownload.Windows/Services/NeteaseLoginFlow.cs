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
        try
        {
            while (true)
            {
                var login = await App.Services.Netease.CreateQrLoginAsync();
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
                    Title = "登录网易云音乐",
                    Content = panel,
                    PrimaryButtonText = "刷新二维码",
                    CloseButtonText = "关闭",
                    DefaultButton = ContentDialogButton.Close,
                    XamlRoot = root,
                };
                using var cancel = new CancellationTokenSource(TimeSpan.FromMinutes(2));
                var confirmed = (NeteaseQrPoll?)null;
                var failure = (string?)null;
                var shown = DialogCoordinator.ShowAsync(dialog);
                async Task PollAsync()
                {
                    try
                    {
                        while (true)
                        {
                            await Task.Delay(2000, cancel.Token);
                            var result = await App.Services.Netease.PollQrLoginAsync(login.Key, cancel.Token);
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
                                    failure = "二维码已过期，请重新获取。";
                                    dialog.Hide();
                                    return;
                                case NeteaseQrState.Failed:
                                    failure = string.IsNullOrEmpty(result.Message) ? "登录验证失败，请关闭后重试。" : result.Message;
                                    dialog.Hide();
                                    return;
                            }
                        }
                    }
                    catch (OperationCanceledException) { }
                    catch (BiliException ex) { failure = ex.Message; dialog.Hide(); }
                    catch (Exception) { failure = "登录验证失败，请关闭后重试。"; dialog.Hide(); }
                }
                var polling = PollAsync();
                var dialogResult = await shown;
                cancel.Cancel();
                await polling;
                if (confirmed is { } poll)
                {
                    if (poll.CookieHeader is not { } cookie) return new LoginResult(LoginOutcome.Failed, "登录成功但未获取到会话信息，请重试。");
                    App.Services.SaveNeteaseSession(cookie, poll.Nickname, poll.UserId);
                    return new LoginResult(LoginOutcome.Success, "网易云音乐登录成功，可返回重试。");
                }
                if (failure != null) return new LoginResult(LoginOutcome.Failed, failure);
                if (dialogResult != ContentDialogResult.Primary) return new LoginResult(LoginOutcome.Canceled, "已取消网易云音乐登录。");
            }
        }
        catch (Exception ex)
        {
            return new LoginResult(LoginOutcome.Failed, ex is BiliException ? ex.Message : "无法生成登录二维码，请检查网络后重试。");
        }
    }
}
