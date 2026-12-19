using BiliDownload.Core;

namespace BiliDownload_Windows.Services;

internal sealed record QueueSummary(int Running, int Waiting, int Paused, int Completed,
    double Progress, double BytesPerSecond, HashSet<Guid> Failed)
{
    private double FixedProgress { get; init; }

    private static double Percent(double value) => double.IsFinite(value) ? Math.Clamp(value, 0, 100) : 0;
    private static double Speed(DownloadTaskData task) => task.State == DownloadState.Downloading &&
        task.Transfer?.BytesPerSecond is > 0 and var rate && double.IsFinite(rate) ? rate : 0;

    public QueueSummary WithProgress(ReadOnlySpan<DownloadTaskData> running)
    {
        var total = FixedProgress;
        double speed = 0;
        foreach (var task in running)
        {
            total += Percent(task.Progress);
            speed += Speed(task);
        }
        var pending = Running + Waiting + Paused;
        return this with { Progress = pending == 0 ? 0 : total / pending, BytesPerSecond = speed };
    }

    public static QueueSummary From(IReadOnlyList<DownloadTaskData> tasks)
    {
        int running = 0, waiting = 0, paused = 0, completed = 0;
        double progress = 0, fixedProgress = 0, speed = 0;
        var failed = new HashSet<Guid>();
        foreach (var task in tasks)
        {
            switch (task.State)
            {
                case DownloadState.Downloading:
                    speed += Speed(task);
                    running++;
                    break;
                case DownloadState.Merging: running++; break;
                case DownloadState.Queued: waiting++; break;
                case DownloadState.Paused: paused++; break;
                case DownloadState.Completed: completed++; continue;
                case DownloadState.Failed: failed.Add(task.Id); continue;
                default: continue;
            }
            // Core reports percentages for all sources, including merges without a known byte size.
            var contribution = Percent(task.Progress);
            progress += contribution;
            if (task.State is DownloadState.Paused or DownloadState.Queued) fixedProgress += contribution;
        }
        var pending = running + waiting + paused;
        return new(running, waiting, paused, completed, pending == 0 ? 0 : progress / pending, speed, failed)
            { FixedProgress = fixedProgress };
    }
}
