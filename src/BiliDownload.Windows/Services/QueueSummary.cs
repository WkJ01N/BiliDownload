using BiliDownload.Core;

namespace BiliDownload_Windows.Services;

internal sealed record QueueSummary(int Running, int Waiting, int Paused, int Completed,
    double Progress, double BytesPerSecond, HashSet<Guid> Failed)
{
    public static QueueSummary From(IReadOnlyList<DownloadTaskData> tasks)
    {
        int running = 0, waiting = 0, paused = 0, completed = 0;
        double progress = 0, speed = 0;
        var failed = new HashSet<Guid>();
        foreach (var task in tasks)
        {
            switch (task.State)
            {
                case DownloadState.Downloading:
                    if (task.Transfer?.BytesPerSecond is > 0 and var rate && double.IsFinite(rate)) speed += rate;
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
            if (double.IsFinite(task.Progress)) progress += Math.Clamp(task.Progress, 0, 100);
        }
        var pending = running + waiting + paused;
        return new(running, waiting, paused, completed, pending == 0 ? 0 : progress / pending, speed, failed);
    }
}
