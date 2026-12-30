using System.Buffers.Binary;

namespace BiliDownload.Core;

/// <summary>
/// Reads the ground-truth video track frame rate directly from an MP4 file's moov/trak/mdia (mdhd + stts) boxes.
/// Avoids Windows Media Foundation defaulting 24fps/23.976fps/60fps streams to 30fps.
/// </summary>
public static class Mp4FrameRateProbe
{
    private const uint BoxMoov = 0x6D6F6F76; // moov
    private const uint BoxTrak = 0x7472616B; // trak
    private const uint BoxMdia = 0x6D646961; // mdia
    private const uint BoxMdhd = 0x6D646864; // mdhd
    private const uint BoxHdlr = 0x68646C72; // hdlr
    private const uint BoxMinf = 0x6D696E66; // minf
    private const uint BoxStbl = 0x7374626C; // stbl
    private const uint BoxStts = 0x73747473; // stts
    private const uint HandlerVide = 0x76696465; // vide

    public static bool TryReadVideoFrameRate(string mp4Path, out uint fpsNum, out uint fpsDen)
    {
        fpsNum = 0;
        fpsDen = 0;
        try
        {
            using var stream = File.OpenRead(mp4Path);
            return TryReadVideoFrameRate(stream, out fpsNum, out fpsDen);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }

    public static bool TryReadVideoFrameRate(Stream stream, out uint fpsNum, out uint fpsDen)
    {
        fpsNum = 0;
        fpsDen = 0;
        if (!stream.CanRead || !stream.CanSeek || stream.Length < 16) return false;
        if (!FindBox(stream, 0, stream.Length, BoxMoov, out var moovContent, out var moovEnd)) return false;

        var pos = moovContent;
        while (TryReadBoxHeader(stream, pos, moovEnd, out var type, out var contentStart, out var boxEnd))
        {
            if (type == BoxTrak && TryInspectTrack(stream, contentStart, boxEnd, out fpsNum, out fpsDen))
                return true;
            pos = boxEnd;
        }
        return false;
    }

    private static bool TryInspectTrack(Stream stream, long start, long end, out uint fpsNum, out uint fpsDen)
    {
        fpsNum = 0;
        fpsDen = 0;
        if (!FindBox(stream, start, end, BoxMdia, out var mdiaStart, out var mdiaEnd)) return false;

        uint timescale = 0;
        var isVideo = false;
        long sttsStart = -1, sttsEnd = -1;

        var pos = mdiaStart;
        while (TryReadBoxHeader(stream, pos, mdiaEnd, out var type, out var contentStart, out var boxEnd))
        {
            if (type == BoxMdhd)
            {
                timescale = ReadMdhdTimescale(stream, contentStart, boxEnd);
            }
            else if (type == BoxHdlr)
            {
                isVideo = ReadHdlrType(stream, contentStart, boxEnd) == HandlerVide;
            }
            else if (type == BoxMinf)
            {
                if (FindBox(stream, contentStart, boxEnd, BoxStbl, out var stblStart, out var stblEnd) &&
                    FindBox(stream, stblStart, stblEnd, BoxStts, out var sStart, out var sEnd))
                {
                    sttsStart = sStart;
                    sttsEnd = sEnd;
                }
            }
            pos = boxEnd;
        }

        if (!isVideo || timescale == 0 || sttsStart < 0) return false;
        return ReadSttsFrameRate(stream, sttsStart, sttsEnd, timescale, out fpsNum, out fpsDen);
    }

    private static uint ReadMdhdTimescale(Stream stream, long start, long end)
    {
        if (end - start < 20) return 0;
        Span<byte> buf = stackalloc byte[24];
        stream.Position = start;
        var read = stream.Read(buf);
        if (read < 16) return 0;
        var version = buf[0];
        if (version == 0 && read >= 16) return BinaryPrimitives.ReadUInt32BigEndian(buf.Slice(12, 4));
        if (version == 1 && read >= 24) return BinaryPrimitives.ReadUInt32BigEndian(buf.Slice(20, 4));
        return 0;
    }

    private static uint ReadHdlrType(Stream stream, long start, long end)
    {
        if (end - start < 12) return 0;
        Span<byte> buf = stackalloc byte[12];
        stream.Position = start;
        if (stream.Read(buf) < 12) return 0;
        return BinaryPrimitives.ReadUInt32BigEndian(buf.Slice(8, 4));
    }

    private static bool ReadSttsFrameRate(Stream stream, long start, long end, uint timescale, out uint fpsNum, out uint fpsDen)
    {
        fpsNum = 0;
        fpsDen = 0;
        if (end - start < 8) return false;
        Span<byte> header = stackalloc byte[8];
        stream.Position = start;
        if (stream.Read(header) < 8) return false;
        var entryCount = BinaryPrimitives.ReadUInt32BigEndian(header.Slice(4, 4));
        if (entryCount == 0 || entryCount > 1_000_000) return false;

        long totalSamples = 0;
        long totalTicks = 0;
        var maxEntries = Math.Min((int)entryCount, 65_536);
        Span<byte> entry = stackalloc byte[8];
        for (var i = 0; i < maxEntries && stream.Position + 8 <= end; i++)
        {
            if (stream.Read(entry) < 8) break;
            var count = BinaryPrimitives.ReadUInt32BigEndian(entry[..4]);
            var delta = BinaryPrimitives.ReadUInt32BigEndian(entry.Slice(4, 4));
            if (count == 0 || delta == 0) continue;
            totalSamples += count;
            totalTicks += (long)count * delta;
        }

        if (totalSamples <= 0 || totalTicks <= 0) return false;
        var avgFps = (double)totalSamples * timescale / totalTicks;
        if (!double.IsFinite(avgFps) || avgFps < 5.0 || avgFps > 240.0) return false;

        // Snap to the closest standard broadcast/web rational frame rate within 0.04% tolerance
        // (keeps 23.976/24, 29.97/30, and 59.94/60 cleanly distinct, since 1001/1000 differs by 0.1%).
        (uint Num, uint Den)[] standards =
        [
            (24000, 1001), (24, 1), (25, 1),
            (30000, 1001), (30, 1),
            (48000, 1001), (48, 1), (50, 1),
            (60000, 1001), (60, 1),
            (120000, 1001), (120, 1),
        ];
        uint bestNum = 0, bestDen = 0;
        var bestErr = 0.0004;
        foreach (var (n, d) in standards)
        {
            var std = (double)n / d;
            var err = Math.Abs(avgFps - std) / std;
            if (err <= bestErr)
            {
                bestErr = err;
                bestNum = n;
                bestDen = d;
            }
        }
        if (bestNum > 0 && bestDen > 0)
        {
            fpsNum = bestNum;
            fpsDen = bestDen;
            return true;
        }

        // Exact rational reduced from totalSamples * timescale / totalTicks
        var scaledNum = (long)Math.Round(avgFps * 1000.0);
        const long scaledDen = 1000L;
        var g = Gcd(scaledNum, scaledDen);
        fpsNum = (uint)(scaledNum / g);
        fpsDen = (uint)(scaledDen / g);
        return fpsNum > 0 && fpsDen > 0;
    }

    private static long Gcd(long a, long b)
    {
        a = Math.Abs(a);
        b = Math.Abs(b);
        while (b != 0)
        {
            var t = a % b;
            a = b;
            b = t;
        }
        return Math.Max(1, a);
    }

    private static bool FindBox(Stream stream, long start, long end, uint targetType, out long contentStart, out long boxEnd)
    {
        var pos = start;
        while (TryReadBoxHeader(stream, pos, end, out var type, out var cStart, out var bEnd))
        {
            if (type == targetType)
            {
                contentStart = cStart;
                boxEnd = bEnd;
                return true;
            }
            pos = bEnd;
        }
        contentStart = 0;
        boxEnd = 0;
        return false;
    }

    private static bool TryReadBoxHeader(Stream stream, long pos, long limit, out uint type, out long contentStart, out long boxEnd)
    {
        type = 0;
        contentStart = 0;
        boxEnd = 0;
        if (pos < 0 || pos + 8 > limit) return false;
        Span<byte> hdr = stackalloc byte[16];
        stream.Position = pos;
        if (stream.Read(hdr[..8]) < 8) return false;
        long size = BinaryPrimitives.ReadUInt32BigEndian(hdr[..4]);
        type = BinaryPrimitives.ReadUInt32BigEndian(hdr.Slice(4, 4));
        var headerLen = 8L;
        if (size == 1)
        {
            if (pos + 16 > limit || stream.Read(hdr.Slice(8, 8)) < 8) return false;
            size = (long)BinaryPrimitives.ReadUInt64BigEndian(hdr.Slice(8, 8));
            headerLen = 16;
        }
        else if (size == 0)
        {
            size = limit - pos;
        }
        if (size < headerLen || pos + size > limit) return false;
        contentStart = pos + headerLen;
        boxEnd = pos + size;
        return true;
    }
}
