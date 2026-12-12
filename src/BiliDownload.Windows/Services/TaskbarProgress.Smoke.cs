namespace BiliDownload_Windows.Services;

internal sealed partial class TaskbarProgress
{
    internal async Task<string> VerifySmokeAsync()
    {
        if (taskbar == null) return "Taskbar unavailable on this desktop.";
        var idle = new QueueSummary(0, 0, 0, 0, 0, 0, []);
        var failed = idle with { Failed = [Guid.NewGuid()] };
        var running = idle with { Running = 1, Paused = 1, Progress = 25 };
        try
        {
            previousFailures = null;
            Update(failed, viewingQueue: false);
            if (target.State != State.NoProgress) throw new InvalidOperationException("Restored failures raised an alert.");
            Update(running, viewingQueue: false);
            Apply();
            if (displayed != (State.Normal, 250UL)) throw new InvalidOperationException("Taskbar progress was not set.");
            for (var i = 26; i <= 50; i++) Update(running with { Progress = i }, viewingQueue: false);
            if (displayed != (State.Normal, 250UL) || !updateTimer.IsRunning)
                throw new InvalidOperationException("The taskbar did not coalesce a burst of updates.");
            await Task.Delay(350);
            if (displayed != (State.Normal, 500UL)) throw new InvalidOperationException("The taskbar missed the last sample.");
            Update(running with { Running = 0 }, viewingQueue: false);
            Apply();
            if (displayed != (State.Paused, 250UL)) throw new InvalidOperationException("Taskbar progress was not paused.");
            Update(failed, viewingQueue: false);
            Apply();
            if (displayed?.State != State.Error || !failureTimer.IsRunning)
                throw new InvalidOperationException("A new failure did not activate the temporary alert.");
            AcknowledgeFailures();
            Update(failed, viewingQueue: false);
            if (displayed?.State != State.NoProgress || failureTimer.IsRunning || target.State != State.NoProgress)
                throw new InvalidOperationException("Reviewing a failure did not clear the taskbar.");
        }
        finally
        {
            Update(idle, viewingQueue: false);
            Apply();
        }
        return "Taskbar checks passed: COM progress, coalescing, pause, recent failure and dismissal.";
    }
}
