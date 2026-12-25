using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.Foundation;

namespace BiliDownload_Windows.Controls;

public sealed partial class ScrollProgressFab : UserControl
{
    private const double RingCenter = 22.0;
    private const double RingRadius = 21.0;
    private const double TrackHeight = 204.0;
    private const double FocusWheelSpanPx = 280.0;
    private const double DialCanvasWidth = 340.0;
    private const double DialCanvasHeight = 156.0;
    private const double DialWheelRadius = 248.0;

    private readonly DispatcherQueueTimer longPressTimer;
    private readonly DispatcherQueueTimer wheelBubbleTimer;
    private readonly DispatcherQueueTimer morphCloseTimer;
    private readonly PointerEventHandler rootDismissPointerHandler;
    private readonly KeyEventHandler rootDismissKeyHandler;
    private UIElement? attachedDismissRoot;
    private double progress;
    private bool enableQuickScrub = true;
    private string scrubberStyle = AppSettings.DefaultQuickScrubberStyle;
    private bool keepOpen = true;
    private bool pointerDown;
    private bool scrubbing;
    private bool scrubberPinned;
    private bool pinnedDragging;
    private uint capturedPointerId;
    private uint pinnedPointerId;
    private double pressStartRootX;
    private double pressStartRootY;
    private double scrubStartProgress;
    private double dialDragStartX;
    private double dialDragStartProgress;
    private double liveScrubProgress;
    private DateTime lastScrubEmitUtc = DateTime.MinValue;
    private IReadOnlyList<DialLandmark> cachedLandmarks = [];

    public Func<double, ScrollScrubIndicator?>? IndicatorProvider { get; set; }
    public Func<IReadOnlyList<DialLandmark>>? LandmarksProvider { get; set; }
    public event EventHandler? ScrollToTopRequested;
    public event EventHandler<double>? ScrubProgressChanged;
    public event EventHandler<bool>? ScrubbingChanged;

    public double Progress
    {
        get => progress;
        set
        {
            var clamped = double.IsFinite(value) ? Math.Clamp(value, 0.0, 1.0) : 0.0;
            if (Math.Abs(progress - clamped) < 0.0005 && ProgressArcPath.Data != null) return;
            progress = clamped;
            if (!scrubbing) UpdateRingGeometry(progress);
        }
    }

    public bool EnableQuickScrub
    {
        get => enableQuickScrub;
        set
        {
            enableQuickScrub = value;
            ToolTipService.SetToolTip(FabSurface, value ? "点击回到顶部，长按拖动或滚轮快速定位" : "回到顶部");
        }
    }

    public string ScrubberStyle
    {
        get => scrubberStyle;
        set => scrubberStyle = AppSettings.NormalizeQuickScrubberStyle(value);
    }

    public bool KeepOpen
    {
        get => keepOpen;
        set
        {
            keepOpen = value;
            if (!value && scrubberPinned && !pointerDown)
                DismissPinnedScrubber();
        }
    }

    public ScrollProgressFab()
    {
        InitializeComponent();
        rootDismissPointerHandler = Root_PreviewPointerPressed;
        rootDismissKeyHandler = Root_PreviewKeyDown;
        longPressTimer = DispatcherQueue.CreateTimer();
        longPressTimer.Interval = TimeSpan.FromMilliseconds(220);
        longPressTimer.IsRepeating = false;
        longPressTimer.Tick += (_, _) =>
        {
            longPressTimer.Stop();
            if (pointerDown && enableQuickScrub) EnterScrubbing();
        };

        wheelBubbleTimer = DispatcherQueue.CreateTimer();
        wheelBubbleTimer.Interval = TimeSpan.FromMilliseconds(950);
        wheelBubbleTimer.IsRepeating = false;
        wheelBubbleTimer.Tick += (_, _) =>
        {
            wheelBubbleTimer.Stop();
            if (!scrubbing) ClosePopup();
        };

        morphCloseTimer = DispatcherQueue.CreateTimer();
        morphCloseTimer.Interval = TimeSpan.FromMilliseconds(170);
        morphCloseTimer.IsRepeating = false;
        morphCloseTimer.Tick += (_, _) =>
        {
            morphCloseTimer.Stop();
            if (!scrubbing) ClosePopup();
        };

        UpdateRingGeometry(0);
        Unloaded += (_, _) =>
        {
            longPressTimer.Stop();
            wheelBubbleTimer.Stop();
            morphCloseTimer.Stop();
            if (scrubbing) ExitScrubbing();
            else ClosePopup();
        };
    }

    private bool IsCameraDial => string.Equals(scrubberStyle, "FocusDial", StringComparison.OrdinalIgnoreCase);

    private void UpdateRingGeometry(double value)
    {
        var clamped = Math.Clamp(value, 0.0, 1.0);
        if (clamped <= 0.002)
        {
            ProgressArcPath.Data = null;
            return;
        }
        var sweepDeg = Math.Min(359.6, clamped * 360.0);
        var startAngle = -Math.PI / 2.0;
        var endAngle = startAngle + sweepDeg * Math.PI / 180.0;
        var startPoint = new Point(RingCenter + RingRadius * Math.Cos(startAngle), RingCenter + RingRadius * Math.Sin(startAngle));
        var endPoint = new Point(RingCenter + RingRadius * Math.Cos(endAngle), RingCenter + RingRadius * Math.Sin(endAngle));

        var figure = new PathFigure { StartPoint = startPoint, IsClosed = false };
        figure.Segments.Add(new ArcSegment
        {
            Point = endPoint,
            Size = new Size(RingRadius, RingRadius),
            IsLargeArc = sweepDeg > 180.0,
            SweepDirection = SweepDirection.Clockwise,
        });
        var geometry = new PathGeometry();
        geometry.Figures.Add(figure);
        ProgressArcPath.Data = geometry;
    }

    private void PositionPopup()
    {
        ScrubberPopup.XamlRoot = XamlRoot;
        if (IsCameraDial)
        {
            // Anchor bottom-right-aligned so the wide camera dome sits nicely at the bottom without clipping right edge.
            ScrubberPopup.HorizontalOffset = 46 - PopupHost.Width;
            ScrubberPopup.VerticalOffset = 46 - PopupHost.Height;
        }
        else
        {
            // Linear rail sits directly over the 46x46 FAB so the button morphs straight upward in-place!
            ScrubberPopup.HorizontalOffset = 46 - PopupHost.Width;
            ScrubberPopup.VerticalOffset = 46 - PopupHost.Height;
        }
    }

    private void EnterScrubbing()
    {
        if (scrubbing) return;
        scrubbing = true;
        wheelBubbleTimer.Stop();
        morphCloseTimer.Stop();
        scrubStartProgress = progress;
        liveScrubProgress = progress;
        cachedLandmarks = LandmarksProvider?.Invoke() ?? [];
        PositionPopup();

        // Smoothly morph the FAB surface away into the expanded rail / camera dial (zero flash!)
        FabSurface.Opacity = 0.0;
        scrubberPinned = keepOpen;
        PopupHost.IsHitTestVisible = scrubberPinned;

        if (IsCameraDial)
        {
            LinearTrackBorder.IsHitTestVisible = false;
            CameraDialHost.IsHitTestVisible = scrubberPinned;
            LinearTrackBorder.Visibility = Visibility.Collapsed;
            IndicatorBubble.Visibility = Visibility.Collapsed;
            CameraDialHost.Visibility = Visibility.Visible;
            UiMotion.AnimateReveal(CameraDialHost, fromOffsetY: 22, durationMs: 200);
        }
        else
        {
            CameraDialHost.IsHitTestVisible = false;
            LinearTrackBorder.IsHitTestVisible = scrubberPinned;
            CameraDialHost.Visibility = Visibility.Collapsed;
            LinearTrackBorder.Visibility = Visibility.Visible;
            IndicatorBubble.Visibility = Visibility.Visible;
            UiMotion.AnimateReveal(LinearTrackBorder, fromOffsetY: 16, durationMs: 180);
            UiMotion.AnimateReveal(IndicatorBubble, fromOffsetY: 8, durationMs: 180);
        }

        if (scrubberPinned) AttachRootDismiss();
        ApplyReadoutSoftBlurVisuals();
        ScrubberPopup.IsOpen = true;
        UpdateScrubberVisuals(liveScrubProgress, showTrack: true);
        ScrubbingChanged?.Invoke(this, true);
    }

    private void ApplyReadoutSoftBlurVisuals()
    {
        var softBlur = App.Services?.Settings?.ScrubberSoftBlur ?? true;
        if (softBlur)
        {
            var dark = PlatformBrandHelper.IsDarkTheme();
            var baseR = (byte)(dark ? 0x16 : 0xF8);
            var baseG = (byte)(dark ? 0x15 : 0xF6);
            var baseB = (byte)(dark ? 0x1C : 0xFB);

            RadialGradientBrush MakeFeatherBrush()
            {
                var brush = new RadialGradientBrush
                {
                    Center = new Point(0.5, 0.5),
                    GradientOrigin = new Point(0.5, 0.5),
                    RadiusX = 0.54,
                    RadiusY = 0.58,
                };
                brush.GradientStops.Add(new GradientStop { Offset = 0.0, Color = Windows.UI.Color.FromArgb(dark ? (byte)0xEA : (byte)0xF0, baseR, baseG, baseB) });
                brush.GradientStops.Add(new GradientStop { Offset = 0.50, Color = Windows.UI.Color.FromArgb(dark ? (byte)0xBE : (byte)0xC8, baseR, baseG, baseB) });
                brush.GradientStops.Add(new GradientStop { Offset = 0.78, Color = Windows.UI.Color.FromArgb(dark ? (byte)0x42 : (byte)0x48, baseR, baseG, baseB) });
                brush.GradientStops.Add(new GradientStop { Offset = 1.0, Color = Windows.UI.Color.FromArgb(0x00, baseR, baseG, baseB) });
                return brush;
            }

            DialReadoutPill.Background = MakeFeatherBrush();
            DialReadoutPill.BorderThickness = new Thickness(0);
            DialReadoutPill.Padding = new Thickness(22, 9, 22, 9);
            DialReadoutPill.Shadow = null;

            IndicatorBubble.Background = MakeFeatherBrush();
            IndicatorBubble.BorderThickness = new Thickness(0);
            IndicatorBubble.Padding = new Thickness(16, 8, 16, 8);
        }
        else
        {
            var cardBg = (Brush)Application.Current.Resources["SaltCardBackgroundBrush"];
            var accentBorder = (Brush)Application.Current.Resources["AccentFillColorDefaultBrush"];

            DialReadoutPill.Background = cardBg;
            DialReadoutPill.BorderBrush = accentBorder;
            DialReadoutPill.BorderThickness = new Thickness(1.2);
            DialReadoutPill.Padding = new Thickness(14, 5, 14, 5);
            DialReadoutPill.Shadow = new ThemeShadow();

            IndicatorBubble.Background = cardBg;
            IndicatorBubble.BorderBrush = accentBorder;
            IndicatorBubble.BorderThickness = new Thickness(1.2);
            IndicatorBubble.Padding = new Thickness(11, 6, 11, 6);
        }
    }

    public void NotifyListScroll()
    {
        if (!scrubberPinned || pinnedDragging || pointerDown) return;
        if ((DateTime.UtcNow - lastScrubEmitUtc).TotalMilliseconds < 240) return;
        DismissPinnedScrubber();
    }

    private void DismissPinnedScrubber()
    {
        if (!scrubberPinned && !scrubbing) return;
        scrubberPinned = false;
        pinnedDragging = false;
        DetachRootDismiss();
        ExitScrubbing();
    }

    private void AttachRootDismiss()
    {
        DetachRootDismiss();
        if (XamlRoot?.Content is UIElement root)
        {
            attachedDismissRoot = root;
            root.AddHandler(UIElement.PointerPressedEvent, rootDismissPointerHandler, handledEventsToo: true);
            root.AddHandler(UIElement.PreviewKeyDownEvent, rootDismissKeyHandler, handledEventsToo: true);
        }
    }

    private void DetachRootDismiss()
    {
        if (attachedDismissRoot == null) return;
        attachedDismissRoot.RemoveHandler(UIElement.PointerPressedEvent, rootDismissPointerHandler);
        attachedDismissRoot.RemoveHandler(UIElement.PreviewKeyDownEvent, rootDismissKeyHandler);
        attachedDismissRoot = null;
    }

    private void Root_PreviewPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (!scrubberPinned || !scrubbing) return;
        try
        {
            FrameworkElement activeHit = IsCameraDial ? CameraDialHitArea : LinearTrackBorder;
            var pt = e.GetCurrentPoint(activeHit).Position;
            var inside = pt.X >= 0 && pt.X <= activeHit.ActualWidth &&
                pt.Y >= 0 && pt.Y <= activeHit.ActualHeight;
            if (!inside) DismissPinnedScrubber();
        }
        catch (Exception)
        {
            DismissPinnedScrubber();
        }
    }

    private void Root_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (scrubberPinned && e.Key == Windows.System.VirtualKey.Escape)
        {
            DismissPinnedScrubber();
            e.Handled = true;
        }
    }

    private void ExitScrubbing()
    {
        if (!scrubbing) return;
        scrubbing = false;
        scrubberPinned = false;
        pinnedDragging = false;
        DetachRootDismiss();
        PopupHost.IsHitTestVisible = false;
        CameraDialHost.IsHitTestVisible = false;
        LinearTrackBorder.IsHitTestVisible = false;
        FabSurface.Opacity = 1.0;
        UiMotion.AnimateScalePulse(FabSurface);
        if (IsCameraDial)
            UiMotion.AnimateHide(CameraDialHost, toOffsetY: 18, durationMs: 150);
        else
        {
            UiMotion.AnimateHide(LinearTrackBorder, toOffsetY: 12, durationMs: 140);
            UiMotion.AnimateHide(IndicatorBubble, toOffsetY: 6, durationMs: 130);
        }
        morphCloseTimer.Stop();
        morphCloseTimer.Start();
        UpdateRingGeometry(progress);
        ScrubbingChanged?.Invoke(this, false);
    }

    private void ClosePopup()
    {
        scrubberPinned = false;
        pinnedDragging = false;
        DetachRootDismiss();
        PopupHost.IsHitTestVisible = false;
        CameraDialHost.IsHitTestVisible = false;
        LinearTrackBorder.IsHitTestVisible = false;
        ScrubberPopup.IsOpen = false;
        LinearTrackBorder.Visibility = Visibility.Collapsed;
        CameraDialHost.Visibility = Visibility.Collapsed;
        IndicatorBubble.Visibility = Visibility.Collapsed;
    }

    private Brush ResolveBrush(string key, Windows.UI.Color fallback) =>
        Application.Current.Resources.TryGetValue(key, out var obj) && obj is Brush b
            ? b
            : new SolidColorBrush(fallback);

    private void RenderCameraDialCanvas(double value)
    {
        CameraDialCanvas.Children.Clear();
        var centerX = DialCanvasWidth / 2.0;
        var domeTopY = 12.0;
        var centerY = domeTopY + DialWheelRadius;

        var cardBrush = ResolveBrush("SaltCardBackgroundBrush", Microsoft.UI.Colors.DimGray);
        var borderBrush = ResolveBrush("CardStrokeColorDefaultBrush", Microsoft.UI.Colors.Gray);
        var accentBrush = ResolveBrush("AccentFillColorDefaultBrush", Microsoft.UI.Colors.DeepPink);
        var primaryTextBrush = ResolveBrush("TextFillColorPrimaryBrush", Microsoft.UI.Colors.White);
        var secondaryTextBrush = ResolveBrush("RadixSecondaryTextBrush", Microsoft.UI.Colors.LightGray);

        // Semi-circular dome surface
        var dome = new Ellipse
        {
            Width = DialWheelRadius * 2.0,
            Height = DialWheelRadius * 2.0,
            Fill = cardBrush,
            Stroke = borderBrush,
            StrokeThickness = 1.2,
            Opacity = 0.96,
        };
        Canvas.SetLeft(dome, centerX - DialWheelRadius);
        Canvas.SetTop(dome, centerY - DialWheelRadius);
        CameraDialCanvas.Children.Add(dome);

        // Rotating radial ticks along the curved rim (96° full travel)
        const double totalSpanDeg = 96.0;
        const int totalTicks = 60;
        var tickOuterR = DialWheelRadius - 10.0;
        for (var i = 0; i <= totalTicks; i++)
        {
            var frac = (double)i / totalTicks;
            var relDeg = (frac - value) * totalSpanDeg;
            if (Math.Abs(relDeg) > 42.0) continue;
            var edgeFade = Math.Clamp(1.0 - Math.Pow(relDeg / 42.0, 2), 0.0, 1.0);
            var isMajor = i % 10 == 0;
            var isMed = i % 5 == 0;
            var len = isMajor ? 15.0 : isMed ? 10.0 : 6.0;
            var rad = (-90.0 + relDeg) * Math.PI / 180.0;
            var cosA = Math.Cos(rad);
            var sinA = Math.Sin(rad);
            var line = new Line
            {
                X1 = centerX + (tickOuterR - len) * cosA,
                Y1 = centerY + (tickOuterR - len) * sinA,
                X2 = centerX + tickOuterR * cosA,
                Y2 = centerY + tickOuterR * sinA,
                Stroke = primaryTextBrush,
                StrokeThickness = isMajor ? 1.8 : 1.1,
                StrokeStartLineCap = PenLineCap.Round,
                StrokeEndLineCap = PenLineCap.Round,
                Opacity = (isMajor ? 0.88 : isMed ? 0.56 : 0.30) * edgeFade,
            };
            CameraDialCanvas.Children.Add(line);
        }

        // Rotating two-line curved real landmarks
        var labelR = DialWheelRadius - 42.0;
        foreach (var lm in cachedLandmarks)
        {
            var relDeg = (lm.Progress - value) * totalSpanDeg;
            if (Math.Abs(relDeg) > 38.0) continue;
            var edgeFade = Math.Clamp(1.0 - Math.Pow(relDeg / 38.0, 2), 0.0, 1.0);
            var nearCenter = Math.Abs(relDeg) < 5.0;
            var rad = (-90.0 + relDeg) * Math.PI / 180.0;
            var x = centerX + labelR * Math.Cos(rad);
            var y = centerY + labelR * Math.Sin(rad);

            var stack = new StackPanel
            {
                Width = 56,
                HorizontalAlignment = HorizontalAlignment.Center,
                Opacity = edgeFade,
                RenderTransformOrigin = new Point(0.5, 0.5),
                RenderTransform = new RotateTransform { Angle = relDeg },
            };
            stack.Children.Add(new TextBlock
            {
                Text = lm.Primary,
                FontSize = 11.5,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = nearCenter ? accentBrush : primaryTextBrush,
                HorizontalAlignment = HorizontalAlignment.Center,
                TextAlignment = TextAlignment.Center,
            });
            if (!string.IsNullOrWhiteSpace(lm.Secondary))
            {
                stack.Children.Add(new TextBlock
                {
                    Text = lm.Secondary,
                    FontSize = 9.5,
                    Foreground = secondaryTextBrush,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    TextAlignment = TextAlignment.Center,
                    Opacity = 0.78,
                });
            }
            Canvas.SetLeft(stack, x - 28);
            Canvas.SetTop(stack, y - 14);
            CameraDialCanvas.Children.Add(stack);
        }

        // Fixed 12-o'clock accent needle
        var needle = new Line
        {
            X1 = centerX,
            Y1 = domeTopY + 7.0,
            X2 = centerX,
            Y2 = domeTopY + 26.0,
            Stroke = accentBrush,
            StrokeThickness = 2.8,
            StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round,
        };
        CameraDialCanvas.Children.Add(needle);
    }

    private void UpdateScrubberVisuals(double value, bool showTrack)
    {
        var clamped = Math.Clamp(value, 0.0, 1.0);
        UpdateRingGeometry(clamped);

        var indicator = IndicatorProvider?.Invoke(clamped);
        if (showTrack && IsCameraDial)
        {
            RenderCameraDialCanvas(clamped);
            if (indicator is { } dialInd)
            {
                DialPrimaryText.Text = dialInd.Primary;
                DialSecondaryText.Text = dialInd.Secondary;
                DialSecondaryText.Visibility = string.IsNullOrWhiteSpace(dialInd.Secondary) ? Visibility.Collapsed : Visibility.Visible;
            }
            return;
        }

        if (showTrack)
        {
            var usableHeight = TrackHeight - 12.0;
            var thumbY = clamped * usableHeight;
            LinearFillBar.Height = Math.Max(0, thumbY + 6.0);
            LinearThumb.Margin = new Thickness(0, thumbY, 0, 0);
        }

        if (indicator is { } ind)
        {
            IndicatorPrimaryText.Text = ind.Primary;
            IndicatorSecondaryText.Text = ind.Secondary;
            IndicatorSecondaryText.Visibility = string.IsNullOrWhiteSpace(ind.Secondary) ? Visibility.Collapsed : Visibility.Visible;
            var bubbleTop = showTrack
                ? Math.Clamp(22.0 + clamped * (TrackHeight - 44.0), 10.0, PopupHost.Height - 54.0)
                : PopupHost.Height - 54.0;
            IndicatorBubble.Margin = new Thickness(0, bubbleTop, showTrack ? 44 : 56, 0);
            IndicatorBubble.Visibility = Visibility.Visible;
        }
        else
        {
            IndicatorBubble.Visibility = Visibility.Collapsed;
        }
    }

    private void Fab_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType == PointerDeviceType.Mouse && !e.GetCurrentPoint(FabSurface).Properties.IsLeftButtonPressed)
            return;
        pointerDown = true;
        capturedPointerId = e.Pointer.PointerId;
        var pt = e.GetCurrentPoint(null).Position;
        pressStartRootX = pt.X;
        pressStartRootY = pt.Y;
        FabSurface.CapturePointer(e.Pointer);
        FabSurface.Opacity = 0.88;
        if (enableQuickScrub)
        {
            longPressTimer.Stop();
            longPressTimer.Start();
        }
        e.Handled = true;
    }

    private void Fab_PointerMoved(object sender, PointerRoutedEventArgs e)
    {
        if (!pointerDown || e.Pointer.PointerId != capturedPointerId) return;
        var pt = e.GetCurrentPoint(null).Position;
        var deltaX = pt.X - pressStartRootX;
        var deltaY = pt.Y - pressStartRootY;
        if (!scrubbing)
        {
            var triggerDist = IsCameraDial ? Math.Abs(deltaX) : Math.Abs(deltaY);
            if (enableQuickScrub && triggerDist >= 12.0)
            {
                longPressTimer.Stop();
                EnterScrubbing();
            }
            return;
        }

        // Option A: Camera Zoom Dial spins horizontally (left = advance 0->1); Linear rail drags vertically.
        var next = IsCameraDial
            ? ScrollScrubberMath.FocusDialHorizontalProgress(deltaX, FocusWheelSpanPx, scrubStartProgress)
            : ScrollScrubberMath.LinearProgress(deltaY, TrackHeight, scrubStartProgress);
        if (Math.Abs(next - liveScrubProgress) >= 1e-6)
        {
            liveScrubProgress = next;
            progress = next;
            lastScrubEmitUtc = DateTime.UtcNow;
            UpdateScrubberVisuals(liveScrubProgress, showTrack: true);
            ScrubProgressChanged?.Invoke(this, liveScrubProgress);
        }
        e.Handled = true;
    }

    private void Linear_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (!scrubberPinned || !scrubbing || IsCameraDial) return;
        if (e.Pointer.PointerDeviceType == PointerDeviceType.Mouse && !e.GetCurrentPoint(LinearTrackBorder).Properties.IsLeftButtonPressed)
            return;
        pinnedDragging = true;
        pinnedPointerId = e.Pointer.PointerId;
        LinearTrackBorder.CapturePointer(e.Pointer);
        ApplyLinearPointerY(e.GetCurrentPoint(LinearTrackBorder).Position.Y);
        e.Handled = true;
    }

    private void Linear_PointerMoved(object sender, PointerRoutedEventArgs e)
    {
        if (!pinnedDragging || IsCameraDial || e.Pointer.PointerId != pinnedPointerId) return;
        ApplyLinearPointerY(e.GetCurrentPoint(LinearTrackBorder).Position.Y);
        e.Handled = true;
    }

    private void ApplyLinearPointerY(double y)
    {
        var h = Math.Max(1.0, LinearTrackBorder.ActualHeight - 20.0);
        var next = Math.Clamp((y - 10.0) / h, 0.0, 1.0);
        if (Math.Abs(next - liveScrubProgress) >= 1e-6)
        {
            liveScrubProgress = next;
            progress = next;
            lastScrubEmitUtc = DateTime.UtcNow;
            UpdateScrubberVisuals(liveScrubProgress, showTrack: true);
            ScrubProgressChanged?.Invoke(this, liveScrubProgress);
        }
    }

    private void Linear_PointerReleased(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(LinearTrackBorder, e.Pointer);
    private void Linear_PointerCanceled(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(LinearTrackBorder, e.Pointer);
    private void Linear_PointerCaptureLost(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(LinearTrackBorder, null);

    private void Dial_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (!scrubberPinned || !scrubbing || !IsCameraDial) return;
        if (e.Pointer.PointerDeviceType == PointerDeviceType.Mouse && !e.GetCurrentPoint(CameraDialHitArea).Properties.IsLeftButtonPressed)
            return;
        pinnedDragging = true;
        pinnedPointerId = e.Pointer.PointerId;
        dialDragStartX = e.GetCurrentPoint(null).Position.X;
        dialDragStartProgress = liveScrubProgress;
        CameraDialHitArea.CapturePointer(e.Pointer);
        e.Handled = true;
    }

    private void Dial_PointerMoved(object sender, PointerRoutedEventArgs e)
    {
        if (!pinnedDragging || !IsCameraDial || e.Pointer.PointerId != pinnedPointerId) return;
        var deltaX = e.GetCurrentPoint(null).Position.X - dialDragStartX;
        var next = ScrollScrubberMath.FocusDialHorizontalProgress(deltaX, FocusWheelSpanPx, dialDragStartProgress);
        if (Math.Abs(next - liveScrubProgress) >= 1e-6)
        {
            liveScrubProgress = next;
            progress = next;
            lastScrubEmitUtc = DateTime.UtcNow;
            UpdateScrubberVisuals(liveScrubProgress, showTrack: true);
            ScrubProgressChanged?.Invoke(this, liveScrubProgress);
        }
        e.Handled = true;
    }

    private void Dial_PointerReleased(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(CameraDialHitArea, e.Pointer);
    private void Dial_PointerCanceled(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(CameraDialHitArea, e.Pointer);
    private void Dial_PointerCaptureLost(object sender, PointerRoutedEventArgs e) => FinishPinnedPointer(CameraDialHitArea, null);

    private void FinishPinnedPointer(UIElement target, Pointer? pointer)
    {
        if (!pinnedDragging) return;
        pinnedDragging = false;
        if (pointer != null) target.ReleasePointerCapture(pointer);
        else target.ReleasePointerCaptures();
    }

    private void Fab_PointerReleased(object sender, PointerRoutedEventArgs e)
    {
        if (!pointerDown || e.Pointer.PointerId != capturedPointerId) return;
        var wasScrubbing = scrubbing;
        FinishPointer(e.Pointer);
        if (!wasScrubbing)
        {
            UiMotion.AnimateScalePulse(FabSurface);
            ScrollToTopRequested?.Invoke(this, EventArgs.Empty);
        }
        e.Handled = true;
    }

    private void Fab_PointerCanceled(object sender, PointerRoutedEventArgs e) => FinishPointer(e.Pointer);
    private void Fab_PointerCaptureLost(object sender, PointerRoutedEventArgs e) => FinishPointer(null);

    private void FinishPointer(Pointer? pointer)
    {
        longPressTimer.Stop();
        pointerDown = false;
        if (pointer != null) FabSurface.ReleasePointerCapture(pointer);
        else FabSurface.ReleasePointerCaptures();
        if (scrubbing)
        {
            if (scrubberPinned && keepOpen) return;
            ExitScrubbing();
        }
        else
        {
            FabSurface.Opacity = 1.0;
        }
    }

    private void Fab_PointerWheelChanged(object sender, PointerRoutedEventArgs e)
    {
        if (!enableQuickScrub) return;
        var delta = e.GetCurrentPoint(FabSurface).Properties.MouseWheelDelta;
        if (delta == 0) return;
        var baseProgress = scrubbing ? liveScrubProgress : progress;
        var next = ScrollScrubberMath.NudgeByWheel(baseProgress, delta);
        liveScrubProgress = next;
        progress = next;
        lastScrubEmitUtc = DateTime.UtcNow;
        if (!scrubbing)
        {
            PositionPopup();
            ApplyReadoutSoftBlurVisuals();
            LinearTrackBorder.Visibility = Visibility.Collapsed;
            CameraDialHost.Visibility = Visibility.Collapsed;
            ScrubberPopup.IsOpen = true;
            UpdateScrubberVisuals(next, showTrack: false);
            wheelBubbleTimer.Stop();
            wheelBubbleTimer.Start();
        }
        else
        {
            UpdateScrubberVisuals(next, showTrack: true);
        }
        ScrubProgressChanged?.Invoke(this, next);
        e.Handled = true;
    }

    private void Fab_PointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (!pointerDown && !scrubbing && Application.Current.Resources.TryGetValue("SaltAccentSoftBackgroundBrush", out var bg) && bg is Brush brush)
            FabSurface.Background = brush;
    }

    private void Fab_PointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (!pointerDown && !scrubbing && Application.Current.Resources.TryGetValue("SaltCardBackgroundBrush", out var bg) && bg is Brush brush)
            FabSurface.Background = brush;
    }

    private void Fab_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key is Windows.System.VirtualKey.Enter or Windows.System.VirtualKey.Space)
        {
            ScrollToTopRequested?.Invoke(this, EventArgs.Empty);
            e.Handled = true;
        }
    }
}
