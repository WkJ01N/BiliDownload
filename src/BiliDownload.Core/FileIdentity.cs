using System.ComponentModel;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace BiliDownload.Core;

public sealed record FileIdentity(long Length, DateTime LastWriteTimeUtc, uint? VolumeSerialNumber = null, ulong? FileId = null)
{
    internal bool Matches(FileIdentity current) =>
        Length == current.Length && LastWriteTimeUtc == current.LastWriteTimeUtc &&
        (VolumeSerialNumber == null || VolumeSerialNumber == current.VolumeSerialNumber) &&
        (FileId == null || FileId == current.FileId);

    public static FileIdentity Capture(string path)
    {
        using var handle = File.OpenHandle(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        return Capture(handle);
    }

    internal static (string Path, FileIdentity Identity) Publish(string staging, string directory, string filename,
        IReadOnlyCollection<string> sidecars)
    {
        // Keep the original file open across the rename. Reopening the destination could
        // accidentally record the identity of a replacement created just after publication.
        using var handle = File.OpenHandle(staging, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete);
        var destination = FileNaming.MoveUnique(staging, directory, filename, sidecars);
        return (destination, Capture(handle));
    }

    private static FileIdentity Capture(SafeFileHandle handle) => OperatingSystem.IsWindows()
        ? WindowsFile.Read(handle)
        : new(RandomAccess.GetLength(handle), File.GetLastWriteTimeUtc(handle));
}

internal static class WindowsFile
{
    private const uint ReadAttributes = 0x80, DeleteAccess = 0x10000, OpenExisting = 3;
    private const uint OpenReparsePoint = 0x00200000, BackupSemantics = 0x02000000;
    private const int FileDispositionInfo = 4;

    internal static FileIdentity Read(SafeFileHandle handle)
    {
        if (!GetFileInformationByHandle(handle, out var info)) throw LastError();
        if ((info.Attributes & (FileAttributes.ReparsePoint | FileAttributes.Directory)) != 0)
            throw CompletedFile.Replaced();
        return new(((long)info.SizeHigh << 32) | info.SizeLow, DateTime.FromFileTimeUtc(info.LastWriteTime),
            info.VolumeSerialNumber, ((ulong)info.IndexHigh << 32) | info.IndexLow);
    }

    internal static void Delete(string path, FileIdentity? expected)
    {
        // Deny concurrent writes and renames. Never fall back to deleting by path after verification.
        using var handle = CreateFileW(Path.GetFullPath(path), ReadAttributes | DeleteAccess, FileShare.Read,
            0, OpenExisting, OpenReparsePoint | BackupSemantics, 0);
        if (handle.IsInvalid)
        {
            var error = Marshal.GetLastPInvokeError();
            if (error is 2 or 3) throw new FileNotFoundException();
            throw new IOException(null, new Win32Exception(error));
        }
        var current = Read(handle);
        if (expected != null && !expected.Matches(current)) throw CompletedFile.Replaced();
        byte deleteFile = 1; // FILE_DISPOSITION_INFO.DeleteFile is a one-byte BOOLEAN.
        if (!SetFileInformationByHandle(handle, FileDispositionInfo, ref deleteFile, sizeof(byte))) throw LastError();
    }

    private static IOException LastError() => new(null, new Win32Exception(Marshal.GetLastPInvokeError()));

    // BY_HANDLE_FILE_INFORMATION uses 4-byte aligned FILETIME pairs.
    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    private struct FileInformation
    {
        public FileAttributes Attributes;
        public long CreationTime, LastAccessTime, LastWriteTime;
        public uint VolumeSerialNumber, SizeHigh, SizeLow, NumberOfLinks, IndexHigh, IndexLow;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    private static extern SafeFileHandle CreateFileW(string path, uint access, FileShare share, nint security,
        uint creation, uint flags, nint template);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetFileInformationByHandle(SafeFileHandle handle, out FileInformation info);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetFileInformationByHandle(SafeFileHandle handle, int infoClass, ref byte info, uint size);
}
