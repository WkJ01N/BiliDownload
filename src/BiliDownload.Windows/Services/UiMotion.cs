using System.Diagnostics;
using System.Runtime.CompilerServices;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Windows.Foundation;

namespace BiliDownload_Windows.Services;

public static class UiMotion
{
    private sealed class TokenBox
    {
        public int Generation;
        public Storyboard? Storyboard;
        public Action? DetachCompleted;
        public Func<MotionFrame>? Sample;
        public bool? VisibleTarget;
    }

    private readonly record struct MotionFrame(double Opacity, double OffsetY, double ScaleX, double ScaleY);
    private sealed record PillSlide(Storyboard Storyboard, double TargetX, Func<double> Sample);

    private static readonly ConditionalWeakTable<UIElement, TokenBox> Tokens = new();
    private static readonly ConditionalWeakTable<Grid, TokenBox> NoticeTokens = new();
    private static readonly ConditionalWeakTable<Border, PillSlide> PillSlides = new();

    public static bool IsSmokeTest { get; set; }

    public static void SetVisibilityAnimated(UIElement element, bool visible, double offsetY = -4,
        int revealMs = 190, int hideMs = 140) =>
        SetVisibilityAnimated(element, visible, offsetY, revealMs, hideMs, 1);

    /// <summary>Shows or hides a floating action as the scroll direction changes.</summary>
    public static void SetFloatingButtonScrollVisibility(UIElement element, bool visible) =>
        SetVisibilityAnimated(element, visible, 12, 220, 170, 0.90);

    public static void AnimateReveal(UIElement element, double fromOffsetY = -8, int durationMs = 220) =>
        AnimateVisibility(element, Tokens.GetOrCreateValue(element), true, fromOffsetY, durationMs, 1, replayEntrance: true);

    public static void AnimateHide(UIElement element, double toOffsetY = -6, int durationMs = 170, Action? onHidden = null) =>
        AnimateVisibility(element, Tokens.GetOrCreateValue(element), false, toOffsetY, durationMs, 1, onHidden: onHidden);

    private static void SetVisibilityAnimated(UIElement element, bool visible, double offsetY,
        int revealMs, int hideMs, double hiddenScale)
    {
        var box = Tokens.GetOrCreateValue(element);
        var currentlyVisible = element.Visibility == Visibility.Visible;
        if (box.Storyboard != null ? box.VisibleTarget == visible : currentlyVisible == visible && (!visible || element.Opacity >= 0.99))
            return;
        AnimateVisibility(element, box, visible, offsetY, visible ? revealMs : hideMs, hiddenScale);
    }

    private static void AnimateVisibility(UIElement element, TokenBox box, bool visible, double offsetY,
        int durationMs, double hiddenScale, bool replayEntrance = false, Action? onHidden = null)
    {
        var transform = GetCompositeTransform(element);
        var resting = new MotionFrame(1, 0, hiddenScale < 1 ? 1 : transform.ScaleX, hiddenScale < 1 ? 1 : transform.ScaleY);
        var hidden = resting with { Opacity = 0, OffsetY = offsetY };
        if (hiddenScale < 1)
        {
            element.RenderTransformOrigin = new Point(0.5, 0.5);
            hidden = hidden with { ScaleX = hiddenScale, ScaleY = hiddenScale };
        }

        var wasVisible = element.Visibility == Visibility.Visible;
        var from = !wasVisible || replayEntrance && box.Storyboard == null
            ? hidden : CaptureFrame(element, transform, box);
        var generation = CancelTransition(box);
        box.VisibleTarget = visible;

        void Finish()
        {
            element.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
            ApplyFrame(element, transform, resting);
            if (!visible) onHidden?.Invoke();
        }

        if (IsSmokeTest || durationMs <= 0 || !visible && !wasVisible)
        {
            Finish();
            return;
        }

        element.Visibility = Visibility.Visible;
        var ease = new CubicEase { EasingMode = visible ? EasingMode.EaseOut : EasingMode.EaseIn };
        Play(element, transform, box, generation, from, visible ? resting : hidden, durationMs, ease, Finish);
    }

    /// <summary>Changes a floating button's icon or label between two short animations.</summary>
    public static void AnimateFloatingButtonState(UIElement icon, Action updateState)
    {
        var box = Tokens.GetOrCreateValue(icon);
        var transform = GetCompositeTransform(icon);
        icon.RenderTransformOrigin = new Point(0.5, 0.5);
        var current = CaptureFrame(icon, transform, box);
        var generation = CancelTransition(box);
        box.VisibleTarget = null;
        var resting = new MotionFrame(1, 0, 1, 1);
        var hidden = new MotionFrame(0, 2, 0.84, 0.84);

        if (IsSmokeTest || icon.Visibility == Visibility.Collapsed)
        {
            ApplyFrame(icon, transform, resting);
            updateState();
            return;
        }

        Play(icon, transform, box, generation, current, hidden, 90,
            new CubicEase { EasingMode = EasingMode.EaseIn }, () =>
            {
                updateState();
                if (box.Generation != generation) return;
                Play(icon, transform, box, generation, hidden, resting, 235,
                    new CubicEase { EasingMode = EasingMode.EaseOut },
                    () => ApplyFrame(icon, transform, resting), new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.4 });
            });
    }

    private static CompositeTransform GetCompositeTransform(UIElement element)
    {
        if (element.RenderTransform is CompositeTransform transform) return transform;
        transform = new CompositeTransform();
        element.RenderTransform = transform;
        return transform;
    }

    private static MotionFrame CaptureFrame(UIElement element, CompositeTransform transform, TokenBox box) =>
        box.Sample?.Invoke() ?? new(element.Opacity, transform.TranslateY, transform.ScaleX, transform.ScaleY);

    private static int CancelTransition(TokenBox box)
    {
        var generation = ++box.Generation;
        var previous = box.Storyboard;
        box.Storyboard = null;
        box.Sample = null;
        box.DetachCompleted?.Invoke();
        box.DetachCompleted = null;
        previous?.Stop();
        return generation;
    }

    private static void ApplyFrame(UIElement element, CompositeTransform transform, MotionFrame frame)
    {
        element.Opacity = frame.Opacity;
        transform.TranslateY = frame.OffsetY;
        transform.ScaleX = frame.ScaleX;
        transform.ScaleY = frame.ScaleY;
    }

    private static void Play(UIElement element, CompositeTransform transform, TokenBox box, int generation,
        MotionFrame from, MotionFrame to, int durationMs, EasingFunctionBase ease, Action onCompleted,
        EasingFunctionBase? scaleEase = null)
    {
        var storyboard = new Storyboard { FillBehavior = FillBehavior.Stop };
        scaleEase ??= ease;
        AddAnimation(element, nameof(UIElement.Opacity), from.Opacity, to.Opacity, ease);
        AddAnimation(transform, nameof(CompositeTransform.TranslateY), from.OffsetY, to.OffsetY, ease);
        AddAnimation(transform, nameof(CompositeTransform.ScaleX), from.ScaleX, to.ScaleX, scaleEase);
        AddAnimation(transform, nameof(CompositeTransform.ScaleY), from.ScaleY, to.ScaleY, scaleEase);
        ApplyFrame(element, transform, to);

        if (storyboard.Children.Count == 0)
        {
            onCompleted();
            return;
        }

        box.Storyboard = storyboard;
        box.Sample = () =>
        {
            // Use the animation clock to sample independently animated properties on reversal.
            var currentTime = (TimeSpan?)storyboard.GetCurrentTime() ?? TimeSpan.Zero;
            var time = Math.Clamp(currentTime.TotalMilliseconds / durationMs, 0, 1);
            var progress = ease.Ease(time);
            var scaleProgress = scaleEase.Ease(time);
            return new(Lerp(from.Opacity, to.Opacity, progress), Lerp(from.OffsetY, to.OffsetY, progress),
                Lerp(from.ScaleX, to.ScaleX, scaleProgress), Lerp(from.ScaleY, to.ScaleY, scaleProgress));
        };
        storyboard.Completed += Completed;
        box.DetachCompleted = () => storyboard.Completed -= Completed;
        try
        {
            storyboard.Begin();
        }
        catch (Exception ex)
        {
            Debug.WriteLine($"Element animation failed: {ex.GetType().Name}");
            Completed(null, null);
        }

        void Completed(object? sender, object? args)
        {
            if (box.Generation != generation || box.Storyboard != storyboard) return;
            storyboard.Completed -= Completed;
            box.Storyboard = null;
            box.DetachCompleted = null;
            box.Sample = null;
            onCompleted();
        }

        void AddAnimation(DependencyObject target, string property, double start, double end, EasingFunctionBase easing)
        {
            if (start == end) return;
            var animation = new DoubleAnimation
            {
                From = start, To = end, Duration = TimeSpan.FromMilliseconds(durationMs), EasingFunction = easing,
            };
            Storyboard.SetTarget(animation, target);
            Storyboard.SetTargetProperty(animation, property);
            storyboard.Children.Add(animation);
        }
    }

    private static double Lerp(double from, double to, double progress) => from + (to - from) * progress;

    public static void AnimateSlidePill(Border pill, double targetX, double targetWidth, bool animate, int durationMs = 230)
    {
        if (targetWidth <= 0) return;
        if (PillSlides.TryGetValue(pill, out var previous) && previous.TargetX == targetX && pill.Width == targetWidth)
            return;
        pill.Width = targetWidth;
        if (pill.RenderTransform is not TranslateTransform transform)
        {
            transform = new TranslateTransform();
            pill.RenderTransform = transform;
        }

        var from = previous?.Sample() ?? transform.X;
        if (previous != null)
        {
            PillSlides.Remove(pill);
            previous.Storyboard.Stop();
        }
        transform.X = targetX;
        if (!animate || IsSmokeTest || durationMs <= 0 || from == targetX) return;

        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        var storyboard = new Storyboard { FillBehavior = FillBehavior.Stop };
        var slide = new DoubleAnimation
        {
            From = from,
            To = targetX,
            Duration = TimeSpan.FromMilliseconds(durationMs),
            EasingFunction = ease,
        };
        Storyboard.SetTarget(slide, transform);
        Storyboard.SetTargetProperty(slide, nameof(TranslateTransform.X));
        storyboard.Children.Add(slide);
        var motion = new PillSlide(storyboard, targetX, () =>
        {
            var elapsed = (TimeSpan?)storyboard.GetCurrentTime() ?? TimeSpan.Zero;
            return Lerp(from, targetX, ease.Ease(Math.Clamp(elapsed.TotalMilliseconds / durationMs, 0, 1)));
        });
        PillSlides.Add(pill, motion);
        storyboard.Completed += (_, _) =>
        {
            if (PillSlides.TryGetValue(pill, out var current) && ReferenceEquals(current, motion))
                PillSlides.Remove(pill);
        };
        try { storyboard.Begin(); }
        catch (Exception ex)
        {
            PillSlides.Remove(pill);
            Debug.WriteLine($"Segment animation failed: {ex.GetType().Name}");
        }
    }

    public static void AnimateScalePulse(UIElement element)
    {
        if (IsSmokeTest) return;
        element.RenderTransformOrigin = new Point(0.5, 0.5);
        var transform = element.RenderTransform as ScaleTransform ?? new ScaleTransform();
        element.RenderTransform = transform;

        var ease = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.35 };
        var sb = new Storyboard();

        var sx = new DoubleAnimation { From = 0.86, To = 1.0, Duration = TimeSpan.FromMilliseconds(240), EasingFunction = ease };
        Storyboard.SetTarget(sx, transform);
        Storyboard.SetTargetProperty(sx, "ScaleX");
        sb.Children.Add(sx);

        var sy = new DoubleAnimation { From = 0.86, To = 1.0, Duration = TimeSpan.FromMilliseconds(240), EasingFunction = ease };
        Storyboard.SetTarget(sy, transform);
        Storyboard.SetTargetProperty(sy, "ScaleY");
        sb.Children.Add(sy);

        sb.Begin();
    }

    public static void BindNoticeHost(Grid host, InfoBar notice, Border progressBar, Action? onClosed = null)
    {
        notice.CloseButtonClick += (_, _) =>
        {
            onClosed?.Invoke();
            progressBar.Visibility = Visibility.Collapsed;
            AnimateHide(host);
        };
    }

    public static async void ShowAnimatedNotice(
        Grid host,
        InfoBar notice,
        Border progressBar,
        string text,
        InfoBarSeverity severity,
        bool hasActions,
        CancellationTokenSource? previousCts,
        Action<CancellationTokenSource?> assignCts,
        int autoDismissMs = 3500)
    {
        var box = NoticeTokens.GetOrCreateValue(host);
        var generation = 0;
        CancellationTokenSource? cts = null;

        try
        {
            generation = CancelTransition(box);
            previousCts?.Cancel();
            previousCts?.Dispose();
            assignCts(null);

            notice.Title = "";
            notice.Message = text;
            notice.Severity = severity;
            notice.IsOpen = true;

            var tintKey = severity switch
            {
                InfoBarSeverity.Success => "SystemFillColorSuccessBrush",
                InfoBarSeverity.Warning => "SystemFillColorCautionBrush",
                InfoBarSeverity.Error => "SystemFillColorCriticalBrush",
                _ => "AccentFillColorDefaultBrush",
            };
            if (Application.Current.Resources.TryGetValue(tintKey, out var brushObj) && brushObj is Brush brush)
                progressBar.Background = brush;

            var shouldAutoDismiss = !IsSmokeTest && !hasActions && severity != InfoBarSeverity.Error && autoDismissMs > 0;
            progressBar.Visibility = shouldAutoDismiss ? Visibility.Visible : Visibility.Collapsed;
            SetVisibilityAnimated(host, true);
            if (!shouldAutoDismiss) return;

            cts = new CancellationTokenSource();
            assignCts(cts);
            progressBar.Opacity = 0.14;
            progressBar.RenderTransformOrigin = new Point(0, 0.5);
            var scale = progressBar.RenderTransform as ScaleTransform ?? new ScaleTransform();
            scale.ScaleX = 1;
            scale.ScaleY = 1;
            progressBar.RenderTransform = scale;

            var storyboard = new Storyboard();
            var countdown = new DoubleAnimation
            {
                From = 1, To = 0, Duration = TimeSpan.FromMilliseconds(autoDismissMs),
            };
            Storyboard.SetTarget(countdown, scale);
            Storyboard.SetTargetProperty(countdown, nameof(ScaleTransform.ScaleX));
            storyboard.Children.Add(countdown);
            box.Storyboard = storyboard;
            storyboard.Begin();

            await Task.Delay(autoDismissMs, cts.Token);
            if (box.Generation == generation && !cts.IsCancellationRequested && notice.IsOpen)
            {
                progressBar.Visibility = Visibility.Collapsed;
                AnimateHide(host, onHidden: () =>
                {
                    if (box.Generation != generation) return;
                    try { notice.IsOpen = false; }
                    catch (Exception ex) { Debug.WriteLine($"Notice dismissal failed: {ex.GetType().Name}"); }
                });
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            Debug.WriteLine($"Notice animation failed: {ex.GetType().Name}");
        }
        finally
        {
            if (box.Generation == generation)
            {
                try
                {
                    box.Storyboard?.Stop();
                    box.Storyboard = null;
                    if (cts != null) assignCts(null);
                }
                catch (Exception ex)
                {
                    Debug.WriteLine($"Notice animation cleanup failed: {ex.GetType().Name}");
                }
            }
            cts?.Dispose();
        }
    }
}
