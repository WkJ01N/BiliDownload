using System.Globalization;

namespace BiliDownload.Core;

public readonly record struct UgoiraFrameSpec(string FilePath, int DelayMs);

public readonly record struct UgoiraRgbaFrame(int Width, int Height, byte[] Rgba, int DelayMs);

public delegate Task<(int Width, int Height, byte[] Rgba)> UgoiraFrameDecoder(string filePath, int maxDimension, CancellationToken ct);

public static class UgoiraGifEncoder
{
    public const int DefaultMaxDimension = 640;
    private const int DefaultDelayMs = 60;

    public static UgoiraFrameDecoder? DefaultFrameDecoder { get; set; }

    public static IReadOnlyList<UgoiraFrameSpec> ParseConcatFile(string concatPath)
    {
        if (!File.Exists(concatPath)) return [];
        var baseDir = Path.GetDirectoryName(concatPath) ?? ".";
        var entries = new List<(string FilePath, int? DelayMs)>();
        string? pendingFile = null;

        foreach (var rawLine in File.ReadLines(concatPath))
        {
            var line = rawLine.Trim();
            if (line.Length == 0 || line[0] == '#') continue;
            if (line.StartsWith("file ", StringComparison.OrdinalIgnoreCase))
            {
                if (pendingFile != null) entries.Add((pendingFile, null));
                var token = line[5..].Trim();
                if (token.Length >= 2 && ((token[0] == '\'' && token[^1] == '\'') || (token[0] == '"' && token[^1] == '"')))
                    token = token[1..^1].Replace("'\\''", "'");
                pendingFile = Path.IsPathRooted(token) ? token : Path.GetFullPath(Path.Combine(baseDir, token));
            }
            else if (line.StartsWith("duration ", StringComparison.OrdinalIgnoreCase))
            {
                var ms = double.TryParse(line[9..].Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var sec) &&
                    double.IsFinite(sec) && sec > 0
                    ? Math.Clamp((int)Math.Round(sec * 1000.0), 20, 60_000)
                    : DefaultDelayMs;
                if (pendingFile != null)
                {
                    entries.Add((pendingFile, ms));
                    pendingFile = null;
                }
            }
        }

        if (pendingFile != null)
        {
            var last = entries.Count > 0 ? entries[^1] : default;
            if (entries.Count == 0 || !string.Equals(last.FilePath, pendingFile, StringComparison.OrdinalIgnoreCase) || last.DelayMs == null)
                entries.Add((pendingFile, DefaultDelayMs));
        }

        return entries.Select(e => new UgoiraFrameSpec(e.FilePath, e.DelayMs ?? DefaultDelayMs)).ToArray();
    }

    public static async Task EncodeFromConcatAsync(
        string concatPath,
        string outputPath,
        UgoiraFrameDecoder decoder,
        Action<double>? onProgress = null,
        CancellationToken ct = default)
    {
        var specs = ParseConcatFile(concatPath).Where(s => File.Exists(s.FilePath)).ToArray();
        if (specs.Length == 0) throw new BiliException("动图帧列表为空，无法生成 GIF。");

        var staged = outputPath + ".tmp";
        try
        {
            await using (var fs = new FileStream(staged, FileMode.Create, FileAccess.Write, FileShare.None, 65536, useAsync: true))
            {
                var width = 0;
                var height = 0;
                for (var i = 0; i < specs.Length; i++)
                {
                    ct.ThrowIfCancellationRequested();
                    var (w, h, rgba) = await decoder(specs[i].FilePath, DefaultMaxDimension, ct);
                    if (w <= 0 || h <= 0 || rgba.Length < w * h * 4)
                        throw new BiliException($"动图第 {i + 1} 帧解码失败，请重试。");
                    if (i == 0)
                    {
                        width = w;
                        height = h;
                        WriteGifHeader(fs, width, height);
                    }
                    else if (w != width || h != height)
                    {
                        rgba = ResizeNearestRgba(rgba, w, h, width, height);
                    }
                    WriteGifFrame(fs, width, height, rgba, specs[i].DelayMs);
                    onProgress?.Invoke(Math.Clamp((double)(i + 1) / specs.Length, 0, 1));
                }
                fs.WriteByte(0x3B);
                await fs.FlushAsync(ct);
            }
            File.Move(staged, outputPath, overwrite: true);
        }
        catch
        {
            try { if (File.Exists(staged)) File.Delete(staged); } catch { }
            throw;
        }
    }

    public static void EncodeRgbaFrames(
        IReadOnlyList<UgoiraRgbaFrame> frames,
        Stream output,
        Action<double>? onProgress = null,
        CancellationToken ct = default)
    {
        if (frames.Count == 0) throw new ArgumentException("frames must not be empty", nameof(frames));
        var width = frames[0].Width;
        var height = frames[0].Height;
        if (width is <= 0 or > 65535 || height is <= 0 or > 65535)
            throw new ArgumentOutOfRangeException(nameof(frames), "Invalid GIF dimensions");

        WriteGifHeader(output, width, height);
        for (var i = 0; i < frames.Count; i++)
        {
            ct.ThrowIfCancellationRequested();
            var frame = frames[i];
            if (frame.Width != width || frame.Height != height)
                throw new ArgumentException("All frames must share the same dimensions", nameof(frames));
            if (frame.Rgba.Length < width * height * 4)
                throw new ArgumentException("Frame RGBA buffer is too small", nameof(frames));
            WriteGifFrame(output, width, height, frame.Rgba, frame.DelayMs);
            onProgress?.Invoke(Math.Clamp((double)(i + 1) / frames.Count, 0, 1));
        }
        output.WriteByte(0x3B);
        output.Flush();
    }

    private static byte[] ResizeNearestRgba(byte[] src, int srcW, int srcH, int dstW, int dstH)
    {
        var dst = new byte[dstW * dstH * 4];
        for (var y = 0; y < dstH; y++)
        {
            var sy = (int)((long)y * srcH / dstH);
            for (var x = 0; x < dstW; x++)
            {
                var sx = (int)((long)x * srcW / dstW);
                var si = (sy * srcW + sx) * 4;
                var di = (y * dstW + x) * 4;
                dst[di] = src[si];
                dst[di + 1] = src[si + 1];
                dst[di + 2] = src[si + 2];
                dst[di + 3] = src[si + 3];
            }
        }
        return dst;
    }

    private static void WriteGifHeader(Stream output, int width, int height)
    {
        output.Write("GIF89a"u8);
        WriteShortLE(output, width);
        WriteShortLE(output, height);
        output.WriteByte(0x70);
        output.WriteByte(0x00);
        output.WriteByte(0x00);
        // NETSCAPE2.0 infinite loop extension
        output.Write([0x21, 0xFF, 0x0B, (byte)'N', (byte)'E', (byte)'T', (byte)'S', (byte)'C', (byte)'A', (byte)'P', (byte)'E', (byte)'2', (byte)'.', (byte)'0', 0x03, 0x01, 0x00, 0x00, 0x00]);
    }

    private static void WriteGifFrame(Stream output, int width, int height, byte[] rgba, int delayMs)
    {
        var (palette, indices) = QuantizeMedianCut(rgba, width * height);
        var delayCs = Math.Clamp((delayMs + 5) / 10, 2, 65535);
        output.WriteByte(0x21);
        output.WriteByte(0xF9);
        output.WriteByte(0x04);
        output.WriteByte(0x04);
        WriteShortLE(output, delayCs);
        output.WriteByte(0x00);
        output.WriteByte(0x00);

        output.WriteByte(0x2C);
        WriteShortLE(output, 0);
        WriteShortLE(output, 0);
        WriteShortLE(output, width);
        WriteShortLE(output, height);
        output.WriteByte(0x87); // Local Color Table, 256 colors
        output.Write(palette);
        WriteLzwImageData(output, indices);
    }

    private sealed class ColorBox
    {
        public readonly int[] Bins;
        public readonly int Start;
        public readonly int End;
        private readonly int[] hist;
        public readonly int RMin, RMax, GMin, GMax, BMin, BMax;
        public readonly long TotalPixels;

        public ColorBox(int[] bins, int start, int end, int[] hist)
        {
            Bins = bins;
            Start = start;
            End = end;
            this.hist = hist;
            int rMin = 31, rMax = 0, gMin = 31, gMax = 0, bMin = 31, bMax = 0;
            long total = 0;
            for (var i = start; i < end; i++)
            {
                var bin = bins[i];
                total += hist[bin];
                var r = (bin >> 10) & 31;
                var g = (bin >> 5) & 31;
                var b = bin & 31;
                if (r < rMin) rMin = r; if (r > rMax) rMax = r;
                if (g < gMin) gMin = g; if (g > gMax) gMax = g;
                if (b < bMin) bMin = b; if (b > bMax) bMax = b;
            }
            RMin = rMin; RMax = rMax;
            GMin = gMin; GMax = gMax;
            BMin = bMin; BMax = bMax;
            TotalPixels = total;
        }

        public bool CanSplit => End - Start > 1;
        public long Priority => TotalPixels * Math.Max(1, Math.Max(RMax - RMin, Math.Max(GMax - GMin, BMax - BMin)));

        public (ColorBox Left, ColorBox Right) Split()
        {
            var rSpan = RMax - RMin;
            var gSpan = GMax - GMin;
            var bSpan = BMax - BMin;
            var channel = rSpan >= gSpan && rSpan >= bSpan ? 0 : gSpan >= bSpan ? 1 : 2;
            Span<int> counts = stackalloc int[32];
            for (var i = Start; i < End; i++) counts[ChannelValue(Bins[i], channel)]++;
            Span<int> offsets = stackalloc int[32];
            var sum = 0;
            for (var c = 0; c < 32; c++) { offsets[c] = sum; sum += counts[c]; }
            var temp = new int[End - Start];
            for (var i = Start; i < End; i++)
            {
                var bin = Bins[i];
                temp[offsets[ChannelValue(bin, channel)]++] = bin;
            }
            Array.Copy(temp, 0, Bins, Start, temp.Length);

            var half = TotalPixels / 2;
            long acc = 0;
            var mid = Start + 1;
            for (var i = Start; i < End - 1; i++)
            {
                acc += hist[Bins[i]];
                mid = i + 1;
                if (acc >= half) break;
            }
            return (new ColorBox(Bins, Start, mid, hist), new ColorBox(Bins, mid, End, hist));
        }

        private static int ChannelValue(int bin, int channel) => channel switch
        {
            0 => (bin >> 10) & 31,
            1 => (bin >> 5) & 31,
            _ => bin & 31,
        };
    }

    private static (byte[] Palette, byte[] Indices) QuantizeMedianCut(byte[] rgba, int pixelCount)
    {
        var hist = new int[32_768];
        for (var i = 0; i < pixelCount; i++)
        {
            var off = i * 4;
            var bin = ((rgba[off] & 0xF8) << 7) | ((rgba[off + 1] & 0xF8) << 2) | (rgba[off + 2] >> 3);
            hist[bin]++;
        }
        var distinct = 0;
        for (var b = 0; b < 32_768; b++) if (hist[b] > 0) distinct++;
        var bins = new int[distinct];
        var pos = 0;
        for (var b = 0; b < 32_768; b++) if (hist[b] > 0) bins[pos++] = b;

        var palette = new byte[256 * 3];
        var lut = new byte[32_768];
        if (distinct == 0) return (palette, new byte[pixelCount]);

        var pq = new PriorityQueue<ColorBox, long>();
        var root = new ColorBox(bins, 0, distinct, hist);
        pq.Enqueue(root, -root.Priority);
        var finished = new List<ColorBox>(256);
        while (pq.Count > 0 && pq.Count + finished.Count < 256)
        {
            var box = pq.Dequeue();
            if (!box.CanSplit) { finished.Add(box); continue; }
            var (left, right) = box.Split();
            pq.Enqueue(left, -left.Priority);
            pq.Enqueue(right, -right.Priority);
        }
        while (pq.Count > 0) finished.Add(pq.Dequeue());

        for (var paletteIdx = 0; paletteIdx < finished.Count; paletteIdx++)
        {
            var box = finished[paletteIdx];
            long rSum = 0, gSum = 0, bSum = 0, wSum = 0;
            for (var i = box.Start; i < box.End; i++)
            {
                var bin = box.Bins[i];
                long w = hist[bin];
                var r5 = (bin >> 10) & 31;
                var g5 = (bin >> 5) & 31;
                var b5 = bin & 31;
                rSum += ((r5 << 3) | (r5 >> 2)) * w;
                gSum += ((g5 << 3) | (g5 >> 2)) * w;
                bSum += ((b5 << 3) | (b5 >> 2)) * w;
                wSum += w;
                lut[bin] = (byte)paletteIdx;
            }
            var denom = Math.Max(1L, wSum);
            var pBase = paletteIdx * 3;
            palette[pBase] = (byte)Math.Clamp((int)(rSum / denom), 0, 255);
            palette[pBase + 1] = (byte)Math.Clamp((int)(gSum / denom), 0, 255);
            palette[pBase + 2] = (byte)Math.Clamp((int)(bSum / denom), 0, 255);
        }

        var indices = new byte[pixelCount];
        for (var i = 0; i < pixelCount; i++)
        {
            var off = i * 4;
            var bin = ((rgba[off] & 0xF8) << 7) | ((rgba[off + 1] & 0xF8) << 2) | (rgba[off + 2] >> 3);
            indices[i] = lut[bin];
        }
        return (palette, indices);
    }

    private static void WriteLzwImageData(Stream output, byte[] indices)
    {
        const int minCodeSize = 8;
        const int clearCode = 1 << minCodeSize;
        const int eoiCode = clearCode + 1;
        output.WriteByte(minCodeSize);

        var block = new byte[255];
        var blockLen = 0;
        var bitBuf = 0;
        var bitCount = 0;

        void FlushBlock()
        {
            if (blockLen <= 0) return;
            output.WriteByte((byte)blockLen);
            output.Write(block, 0, blockLen);
            blockLen = 0;
        }

        void EmitCode(int code, int codeSize)
        {
            bitBuf |= code << bitCount;
            bitCount += codeSize;
            while (bitCount >= 8)
            {
                block[blockLen++] = (byte)(bitBuf & 0xFF);
                if (blockLen == 255) FlushBlock();
                bitBuf >>>= 8;
                bitCount -= 8;
            }
        }

        const int tableCap = 8192;
        const int tableMask = tableCap - 1;
        var keys = new int[tableCap];
        var vals = new int[tableCap];
        var stamps = new int[tableCap];
        var stamp = 1;

        var codeSize = minCodeSize + 1;
        var nextCode = eoiCode + 1;

        EmitCode(clearCode, codeSize);
        if (indices.Length > 0)
        {
            var prefix = (int)indices[0];
            for (var i = 1; i < indices.Length; i++)
            {
                var k = (int)indices[i];
                var key = (prefix << 8) | k;
                var slot = (int)((uint)(key * unchecked((int)2654435761u)) >> 19) & tableMask;
                var found = -1;
                while (stamps[slot] == stamp)
                {
                    if (keys[slot] == key) { found = vals[slot]; break; }
                    slot = (slot + 1) & tableMask;
                }
                if (found >= 0)
                {
                    prefix = found;
                }
                else
                {
                    EmitCode(prefix, codeSize);
                    if (nextCode < 4096)
                    {
                        keys[slot] = key;
                        vals[slot] = nextCode;
                        stamps[slot] = stamp;
                        if (nextCode == (1 << codeSize) && codeSize < 12) codeSize++;
                        nextCode++;
                    }
                    else
                    {
                        EmitCode(clearCode, codeSize);
                        stamp++;
                        if (stamp == 0) { Array.Clear(stamps); stamp = 1; }
                        codeSize = minCodeSize + 1;
                        nextCode = eoiCode + 1;
                    }
                    prefix = k;
                }
            }
            EmitCode(prefix, codeSize);
            if (nextCode == (1 << codeSize) && codeSize < 12) codeSize++;
        }
        EmitCode(eoiCode, codeSize);
        if (bitCount > 0) block[blockLen++] = (byte)(bitBuf & 0xFF);
        FlushBlock();
        output.WriteByte(0x00);
    }

    private static void WriteShortLE(Stream output, int value)
    {
        output.WriteByte((byte)(value & 0xFF));
        output.WriteByte((byte)((value >> 8) & 0xFF));
    }
}
