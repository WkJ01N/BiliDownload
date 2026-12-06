namespace BiliDownload_Windows.Services;

internal static class ShortcutRecording
{
    private static int activeSessions;

    public static bool IsActive => Volatile.Read(ref activeSessions) > 0;

    // Keep the lease until the shortcut editor accepts or cancels the recording.
    public static IDisposable Begin()
    {
        Interlocked.Increment(ref activeSessions);
        return new Session();
    }

    private sealed class Session : IDisposable
    {
        private int disposed;

        public void Dispose()
        {
            if (Interlocked.Exchange(ref disposed, 1) == 0)
                Interlocked.Decrement(ref activeSessions);
        }
    }
}
