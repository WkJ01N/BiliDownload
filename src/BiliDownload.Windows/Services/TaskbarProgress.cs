using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;

namespace BiliDownload_Windows.Services;

/// <summary>Owns the taskbar COM object and its timers on the window's UI thread.</summary>
internal sealed partial class TaskbarProgress : IDisposable
{
    private enum State : uint { NoProgress = 0, Normal = 2, Error = 4, Paused = 8 }
    private const ulong Scale = 1000;
    private readonly nint window;
    private readonly DispatcherQueueTimer updateTimer, failureTimer;
    private ITaskbarList3? taskbar;
    private HashSet<Guid>? previousFailures;
    private readonly HashSet<Guid> recentFailures = [];
    private (State State, ulong Value) target;
    private (State State, ulong Value)? displayed;
    private long lastUpdate;
    private bool disposed;

    public TaskbarProgress(nint window, DispatcherQueue dispatcher)
    {
        this.window = window;
        updateTimer = dispatcher.CreateTimer();
        updateTimer.IsRepeating = false;
        updateTimer.Tick += ApplyPending;
        failureTimer = dispatcher.CreateTimer();
        failureTimer.IsRepeating = false;
        failureTimer.Interval = TimeSpan.FromSeconds(6);
        failureTimer.Tick += ExpireFailures;
        Connect();
    }

    private void Connect()
    {
        try
        {
            taskbar = (ITaskbarList3)new TaskbarList();
            taskbar.HrInit();
        }
        catch (Exception) { Release(); }
    }

    public void Update(QueueSummary summary, bool viewingQueue)
    {
        if (disposed) return;
        // The first snapshot includes restored failures. Only new failures warrant an alert.
        if (!ReferenceEquals(previousFailures, summary.Failed))
        {
            recentFailures.IntersectWith(summary.Failed);
            if (!viewingQueue && previousFailures != null)
                foreach (var id in summary.Failed)
                    if (!previousFailures.Contains(id) && recentFailures.Add(id)) failureTimer.Start();
            previousFailures = summary.Failed;
        }
        if (failureTimer.IsRunning && (viewingQueue || recentFailures.Count == 0)) AcknowledgeFailures();

        var state = summary switch
        {
            { Running: > 0 } => State.Normal,
            { Paused: > 0 } => State.Paused,
            { Waiting: 0 } when recentFailures.Count > 0 => State.Error,
            _ => State.NoProgress
        };
        var value = state switch
        {
            State.NoProgress => 0UL,
            State.Error => Scale,
            _ => Math.Max(1UL, (ulong)Math.Round(summary.Progress * Scale / 100))
        };
        target = (state, value);
        if (target == displayed || updateTimer.IsRunning) return;
        var delay = 250 - (Environment.TickCount64 - lastUpdate);
        if (delay <= 0 || displayed == null) Apply();
        else
        {
            updateTimer.Interval = TimeSpan.FromMilliseconds(delay);
            updateTimer.Start();
        }
    }

    private void ApplyPending(DispatcherQueueTimer sender, object args) => Apply();
    private void ExpireFailures(DispatcherQueueTimer sender, object args) => AcknowledgeFailures();

    public void AcknowledgeFailures()
    {
        failureTimer.Stop();
        recentFailures.Clear();
        if (target.State != State.Error) return;
        target = default;
        Apply();
    }

    public void Restore()
    {
        if (disposed) return;
        Release();
        Connect();
        displayed = null;
        Apply();
    }

    private void Apply()
    {
        updateTimer.Stop();
        if (taskbar == null || displayed == target) return;
        try
        {
            if (target.State != State.NoProgress) taskbar.SetProgressValue(window, target.Value, Scale);
            if (displayed?.State != target.State) taskbar.SetProgressState(window, target.State);
            displayed = target;
            lastUpdate = Environment.TickCount64;
        }
        catch (Exception) { displayed = null; } // Explorer may be restarting or the button may not exist yet.
    }

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        updateTimer.Tick -= ApplyPending;
        failureTimer.Tick -= ExpireFailures;
        failureTimer.Stop();
        target = default;
        Apply();
        Release();
    }

    private void Release()
    {
        if (taskbar == null) return;
        try { Marshal.FinalReleaseComObject(taskbar); }
        catch (Exception) { }
        taskbar = null;
    }

    [ComImport, Guid("56FDF344-FD6D-11D0-958A-006097C9A090")]
    private class TaskbarList { }

    [ComImport, Guid("EA1AFB91-9E28-4B86-90E9-9E9F8A5EEFAF"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ITaskbarList3
    {
        // Keep the inherited ITaskbarList and ITaskbarList2 vtable slots in order.
        void HrInit();
        void AddTab(nint hwnd);
        void DeleteTab(nint hwnd);
        void ActivateTab(nint hwnd);
        void SetActiveAlt(nint hwnd);
        void MarkFullscreenWindow(nint hwnd, [MarshalAs(UnmanagedType.Bool)] bool fullscreen);
        void SetProgressValue(nint hwnd, ulong completed, ulong total);
        void SetProgressState(nint hwnd, State flags);
    }
}
