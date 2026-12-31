using System.Runtime.InteropServices;
using BiliDownload.Core;
using Windows.Win32;
using Windows.Win32.Foundation;
using Windows.Win32.Graphics.Direct3D;
using Windows.Win32.Graphics.Direct3D11;
using Windows.Win32.Graphics.Dxgi.Common;
using Windows.Win32.Media.MediaFoundation;

namespace BiliDownload_Windows.Services;

/// <summary>
/// Pure Windows native GPU hardware video compressor:
/// Media Foundation SourceReader (DXVA/D3D11VA HW Decode -> native NV12 GPU surface)
/// -> Media Foundation SinkWriter (HW HEVC / H.264 High Profile Encode + zero-reencode compressed audio pass-through).
/// Zero external binary dependencies.
/// </summary>
internal static unsafe class WindowsGpuVideoCompressor
{
    private const uint MfReadWriteFirstVideoStream = 0xFFFFFFFC;
    private const uint MfReadWriteFirstAudioStream = 0xFFFFFFFD;
    private const uint MfReadWriteAllStreams = 0xFFFFFFFE;
    private const uint MfReadWriteMediaSource = 0xFFFFFFFF;
    private const uint MfSourceReaderFlagEndOfStream = 0x00000002;
    private const uint MfSourceReaderFlagStreamTick = 0x00000100;
    private const uint MfVideoInterlaceProgressive = 2;

    // Standard Media Foundation GUIDs (avoids changing NativeMethods.txt).
    private static readonly Guid MfMpeg4SinkMoovBeforeMdat = new("276d20a7-52f6-4090-9a0e-b363c9b29a8e");
    private static readonly Guid MfVideoFormatHevc = new("43564548-0000-0010-8000-00aa00389b71");
    private static readonly Guid MftCategoryVideoEncoder = new("f79eac7d-e545-4387-bdee-d647d7bde42a");

    private static readonly Lazy<bool> HevcProbeResult = new(ProbeHardwareHevcEncoder);

    public static bool IsAvailable => WindowsGpuDanmakuBurner.IsAvailable;
    public static bool IsHevcEncoderAvailable => IsAvailable && HevcProbeResult.Value;

    private static bool ProbeHardwareHevcEncoder()
    {
        var mfStarted = false;
        try
        {
            if (PInvoke.MFStartup(PInvoke.MF_VERSION, 0).Failed) return false;
            mfStarted = true;
            var outType = new MFT_REGISTER_TYPE_INFO
            {
                guidMajorType = PInvoke.MFMediaType_Video,
                guidSubtype = MfVideoFormatHevc,
            };
            IMFActivate** activates = null;
            uint count = 0;
            var hr = PInvoke.MFTEnumEx(
                MftCategoryVideoEncoder,
                MFT_ENUM_FLAG.MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG.MFT_ENUM_FLAG_SORTANDFILTER,
                null,
                outType,
                out activates,
                out count);
            if (activates != null)
            {
                for (uint i = 0; i < count; i++)
                {
                    if (activates[i] != null) activates[i]->Release();
                }
                Marshal.FreeCoTaskMem((nint)activates);
            }
            return hr.Succeeded && count > 0;
        }
        catch (Exception)
        {
            return false;
        }
        finally
        {
            if (mfStarted) PInvoke.MFShutdown();
        }
    }

    public static Task<VideoCompressionOutcome?> CompressAsync(
        string inputPath,
        string outputPath,
        VideoCompressionOptions options,
        Func<double?, string, Task>? progress,
        CancellationToken ct)
    {
        return Task.Run(() => CompressSync(inputPath, outputPath, options, progress, ct), ct);
    }

    private static VideoCompressionOutcome? CompressSync(
        string inputPath,
        string outputPath,
        VideoCompressionOptions options,
        Func<double?, string, Task>? progress,
        CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var originalBytes = new FileInfo(inputPath).Length;
        var mfStarted = false;
        ID3D11Device* d3dDevice = null;
        ID3D11DeviceContext* d3dContext = null;
        ID3D11Multithread* multithread = null;
        ID3D11VideoDevice* videoDevice = null;
        ID3D11VideoContext* videoContext = null;
        ID3D11VideoProcessorEnumerator* vpEnum = null;
        ID3D11VideoProcessor* videoProc = null;
        IMFDXGIDeviceManager* dxgiManager = null;
        IMFAttributes* readerAttrs = null;
        IMFSourceReader* reader = null;
        IMFMediaType* nativeVideoType = null;
        IMFMediaType* decodeType = null;
        IMFMediaType* currentVideoType = null;
        IMFMediaType* nativeAudioType = null;
        IMFAttributes* writerAttrs = null;
        IMFSinkWriter* writer = null;
        IMFMediaType* outVideoType = null;
        IMFMediaType* inVideoType = null;
        var success = false;

        try
        {
            CheckHr(PInvoke.MFStartup(PInvoke.MF_VERSION, 0), "MFStartup");
            mfStarted = true;

            var levels = stackalloc D3D_FEATURE_LEVEL[]
            {
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_11_1,
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_11_0,
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_10_1,
            };
            D3D_FEATURE_LEVEL chosenLevel;
            CheckHr(PInvoke.D3D11CreateDevice(
                null,
                D3D_DRIVER_TYPE.D3D_DRIVER_TYPE_HARDWARE,
                HMODULE.Null,
                D3D11_CREATE_DEVICE_FLAG.D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_FLAG.D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                levels,
                3,
                7,
                &d3dDevice,
                &chosenLevel,
                &d3dContext), "D3D11CreateDevice");

            var mtIid = typeof(ID3D11Multithread).GUID;
            void* mtPtr = null;
            if (d3dDevice->QueryInterface(&mtIid, &mtPtr).Succeeded && mtPtr != null)
            {
                multithread = (ID3D11Multithread*)mtPtr;
                multithread->SetMultithreadProtected(true);
            }

            uint resetToken;
            CheckHr(PInvoke.MFCreateDXGIDeviceManager(&resetToken, &dxgiManager), "MFCreateDXGIDeviceManager");
            CheckHr(dxgiManager->ResetDevice((Windows.Win32.System.Com.IUnknown*)d3dDevice, resetToken), "ResetDevice");

            CheckHr(PInvoke.MFCreateAttributes(&readerAttrs, 3), "MFCreateAttributes(reader)");
            CheckHr(readerAttrs->SetUnknown(PInvoke.MF_SOURCE_READER_D3D_MANAGER, (Windows.Win32.System.Com.IUnknown*)dxgiManager), "SetD3DManager");
            CheckHr(readerAttrs->SetUINT32(PInvoke.MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, 1), "SetReaderHwTransforms");

            fixed (char* pInput = inputPath)
            {
                if (PInvoke.MFCreateSourceReaderFromURL(pInput, readerAttrs, &reader).Failed || reader == null)
                    return null; // Unsupported container -> let FFmpeg fallback handle it.
            }

            CheckHr(reader->SetStreamSelection(MfReadWriteAllStreams, false), "DeselectAll");
            CheckHr(reader->SetStreamSelection(MfReadWriteFirstVideoStream, true), "SelectVideo");
            CheckHr(reader->GetNativeMediaType(MfReadWriteFirstVideoStream, 0, &nativeVideoType), "GetNativeVideoType");

            var (nativeFpsNum, nativeFpsDen) = GetUInt64PairOrDefault(nativeVideoType, PInvoke.MF_MT_FRAME_RATE, 0, 0);
            uint fpsNum = nativeFpsNum, fpsDen = nativeFpsDen;
            if (Mp4FrameRateProbe.TryReadVideoFrameRate(inputPath, out var mp4FpsNum, out var mp4FpsDen))
            {
                var nativeValid = nativeFpsNum > 0 && nativeFpsDen > 0;
                var nativeRate = nativeValid ? (double)nativeFpsNum / nativeFpsDen : 0.0;
                var mp4Rate = (double)mp4FpsNum / mp4FpsDen;
                if (!nativeValid || nativeRate < 5.0 || nativeRate > 240.0 ||
                    (Math.Abs(nativeRate - 30.0) < 0.05 && Math.Abs(mp4Rate - 30.0) > 0.5))
                {
                    fpsNum = mp4FpsNum;
                    fpsDen = mp4FpsDen;
                }
            }
            if (fpsNum == 0 || fpsDen == 0) { fpsNum = 30; fpsDen = 1; }

            CheckHr(PInvoke.MFCreateMediaType(&decodeType), "MFCreateMediaType(nv12)");
            CheckHr(decodeType->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video), "SetMajorVideo");
            CheckHr(decodeType->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_NV12), "SetSubtypeNv12");
            if (reader->SetCurrentMediaType(MfReadWriteFirstVideoStream, null, decodeType).Failed)
                return null; // Hardware decoder couldn't output NV12 -> fallback to FFmpeg.
            CheckHr(reader->GetCurrentMediaType(MfReadWriteFirstVideoStream, &currentVideoType), "GetCurrentVideoType");

            var (width, height) = GetUInt64Pair(currentVideoType, PInvoke.MF_MT_FRAME_SIZE);
            if (width == 0 || height == 0 || (width & 1) != 0 || (height & 1) != 0)
                return null;

            nativeVideoType->GetUINT32(PInvoke.MF_MT_AVG_BITRATE, out var srcBitrate);
            var srcCodecName = "avc";
            if (nativeVideoType->GetGUID(PInvoke.MF_MT_SUBTYPE, out var srcSubtype).Succeeded)
            {
                var bytes = srcSubtype.ToByteArray();
                var fourCc = System.Text.Encoding.ASCII.GetString(bytes, 0, 4).ToUpperInvariant();
                if (fourCc is "HEVC" or "HVC1" or "H265") srcCodecName = "hevc";
                else if (fourCc is "AV01") srcCodecName = "av1";
                else if (fourCc is "VP90") srcCodecName = "vp9";
            }

            long duration100ns = 0;
            if (reader->GetPresentationAttribute(MfReadWriteMediaSource, PInvoke.MF_PD_DURATION, out var durVar).Succeeded)
            {
                duration100ns = (long)durVar.Anonymous.Anonymous.Anonymous.uhVal;
                PInvoke.PropVariantClear(&durVar);
            }

            var srcVideoStreamIdx = FindSelectedStreamIndex(reader, PInvoke.MFMediaType_Video);
            var hasAudio = false;
            uint srcAudioBitrate = 0;
            uint srcAudioStreamIdx = uint.MaxValue;
            if (reader->GetNativeMediaType(MfReadWriteFirstAudioStream, 0, &nativeAudioType).Succeeded && nativeAudioType != null)
            {
                nativeAudioType->GetUINT32(PInvoke.MF_MT_AVG_BITRATE, out srcAudioBitrate);
                if (reader->SetStreamSelection(MfReadWriteFirstAudioStream, true).Succeeded)
                {
                    hasAudio = true;
                    srcAudioStreamIdx = FindSelectedStreamIndex(reader, PInvoke.MFMediaType_Audio);
                }
            }

            var measuredSourceBitrate = DanmakuBurnBitrate.MeasureSourceVideoBitrateBps(
                originalBytes, duration100ns / 10L, srcBitrate, srcAudioBitrate, hasAudio);
            var fps = fpsDen > 0 ? (double)fpsNum / fpsDen : 30.0;
            var hevcAvailable = options.PreferHevc && IsHevcEncoderAvailable;
            var plan = VideoCompressionPolicy.Plan(
                width, height, fps, measuredSourceBitrate, srcCodecName,
                options.Preset, options.PreferHevc, hevcAvailable);

            if (!plan.ShouldCompress)
            {
                return new VideoCompressionOutcome(
                    Compressed: false,
                    KeptOriginal: true,
                    OriginalBytes: originalBytes,
                    FinalBytes: originalBytes,
                    OutputPath: inputPath,
                    CodecUsed: srcCodecName.ToUpperInvariant(),
                    UsedHardware: true,
                    Summary: plan.SkipReason);
            }

            // Create SinkWriter with GPU hardware encoder + faststart moov placement.
            CheckHr(PInvoke.MFCreateAttributes(&writerAttrs, 5), "MFCreateAttributes(writer)");
            CheckHr(writerAttrs->SetUnknown(PInvoke.MF_SINK_WRITER_D3D_MANAGER, (Windows.Win32.System.Com.IUnknown*)dxgiManager), "SetWriterD3DManager");
            CheckHr(writerAttrs->SetUINT32(PInvoke.MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, 1), "SetWriterHwTransforms");
            CheckHr(writerAttrs->SetUINT32(PInvoke.MF_SINK_WRITER_DISABLE_THROTTLING, 1), "SetDisableThrottling");
            writerAttrs->SetUINT32(MfMpeg4SinkMoovBeforeMdat, 1);

            fixed (char* pOutput = outputPath)
            {
                CheckHr(PInvoke.MFCreateSinkWriterFromURL(pOutput, null, writerAttrs, &writer), "MFCreateSinkWriterFromURL");
            }

            var yuvMatrix = height >= 720 ? 1u /* BT.709 */ : 2u /* BT.601 */;

            var activeCodec = plan.TargetCodec;
            uint outVideoStreamIdx = 0;
            if (!TryConfigureEncoder(writer, activeCodec, plan.TargetVideoBitrateBps, width, height, fpsNum, fpsDen, yuvMatrix,
                    ref outVideoType, ref inVideoType, out outVideoStreamIdx))
            {
                if (activeCodec == VideoCompressionCodec.Hevc)
                {
                    // Re-create SinkWriter cleanly and fall back to H.264 High Profile.
                    Release(ref writer);
                    try { if (File.Exists(outputPath)) File.Delete(outputPath); } catch { }
                    var h264Plan = VideoCompressionPolicy.Plan(
                        width, height, fps, measuredSourceBitrate, srcCodecName,
                        options.Preset, preferHevc: false, hevcEncoderAvailable: false);
                    if (!h264Plan.ShouldCompress)
                    {
                        return new VideoCompressionOutcome(
                            Compressed: false,
                            KeptOriginal: true,
                            OriginalBytes: originalBytes,
                            FinalBytes: originalBytes,
                            OutputPath: inputPath,
                            CodecUsed: srcCodecName.ToUpperInvariant(),
                            UsedHardware: true,
                            Summary: h264Plan.SkipReason);
                    }
                    fixed (char* pOutput = outputPath)
                    {
                        CheckHr(PInvoke.MFCreateSinkWriterFromURL(pOutput, null, writerAttrs, &writer), "MFCreateSinkWriterFromURL(H264)");
                    }
                    activeCodec = VideoCompressionCodec.H264;
                    if (!TryConfigureEncoder(writer, activeCodec, h264Plan.TargetVideoBitrateBps, width, height, fpsNum, fpsDen, yuvMatrix,
                            ref outVideoType, ref inVideoType, out outVideoStreamIdx))
                        return null;
                }
                else
                {
                    return null;
                }
            }

            // Audio stream: zero-reencode direct pass-through (100% lossless audio preservation!).
            uint outAudioStreamIdx = uint.MaxValue;
            if (hasAudio && nativeAudioType != null)
            {
                if (!(writer->AddStream(nativeAudioType, &outAudioStreamIdx).Succeeded &&
                      writer->SetInputMediaType(outAudioStreamIdx, nativeAudioType, null).Succeeded))
                {
                    // Audio codec not compatible with MP4 pass-through (e.g., Opus in WebM/MKV) -> let FFmpeg handle cleanly.
                    return null;
                }
            }

            // D3D11 VideoProcessor for GPU crop when decoder outputs padded NV12 dimensions (e.g. 1088 -> 1080).
            var vdIid = typeof(ID3D11VideoDevice).GUID;
            void* vdPtr = null;
            CheckHr(d3dDevice->QueryInterface(&vdIid, &vdPtr), "QueryID3D11VideoDevice");
            videoDevice = (ID3D11VideoDevice*)vdPtr;

            var vcIid = typeof(ID3D11VideoContext).GUID;
            void* vcPtr = null;
            CheckHr(d3dContext->QueryInterface(&vcIid, &vcPtr), "QueryID3D11VideoContext");
            videoContext = (ID3D11VideoContext*)vcPtr;

            var vpContent = new D3D11_VIDEO_PROCESSOR_CONTENT_DESC
            {
                InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT.D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE,
                InputFrameRate = new DXGI_RATIONAL { Numerator = fpsNum, Denominator = fpsDen },
                InputWidth = width,
                InputHeight = height,
                OutputFrameRate = new DXGI_RATIONAL { Numerator = fpsNum, Denominator = fpsDen },
                OutputWidth = width,
                OutputHeight = height,
                Usage = D3D11_VIDEO_USAGE.D3D11_VIDEO_USAGE_PLAYBACK_NORMAL,
            };
            CheckHr(videoDevice->CreateVideoProcessorEnumerator(&vpContent, &vpEnum), "CreateVideoProcessorEnumerator");
            CheckHr(videoDevice->CreateVideoProcessor(vpEnum, 0, &videoProc), "CreateVideoProcessor");

            var activeRect = new RECT { left = 0, top = 0, right = (int)width, bottom = (int)height };
            var isHdColor = height >= 720;
            var yuvColorSpace = new D3D11_VIDEO_PROCESSOR_COLOR_SPACE
            {
                _bitfield = (isHdColor ? 0x04u : 0x00u) | 0x10u,
            };
            videoContext->VideoProcessorSetStreamSourceRect(videoProc, 0, true, &activeRect);
            videoContext->VideoProcessorSetStreamDestRect(videoProc, 0, true, &activeRect);
            videoContext->VideoProcessorSetOutputTargetRect(videoProc, true, &activeRect);

            var nv12TexDesc = new D3D11_TEXTURE2D_DESC
            {
                Width = width,
                Height = height,
                MipLevels = 1,
                ArraySize = 1,
                Format = DXGI_FORMAT.DXGI_FORMAT_NV12,
                SampleDesc = new DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
                Usage = D3D11_USAGE.D3D11_USAGE_DEFAULT,
                BindFlags = D3D11_BIND_FLAG.D3D11_BIND_RENDER_TARGET,
                CPUAccessFlags = 0,
                MiscFlags = 0,
            };
            var vpOutDesc = new D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC
            {
                ViewDimension = D3D11_VPOV_DIMENSION.D3D11_VPOV_DIMENSION_TEXTURE2D,
            };
            vpOutDesc.Anonymous.Texture2D = new D3D11_TEX2D_VPOV { MipSlice = 0 };

            var codecLabel = activeCodec == VideoCompressionCodec.Hevc ? "HEVC" : "H.264";
            var defaultSampleDur = (long)(10_000_000UL * fpsDen / fpsNum);
            if (defaultSampleDur <= 0) defaultSampleDur = 333_333;
            uint videoFrameIdx = 0;

            CheckHr(writer->BeginWriting(), "BeginWriting");
            progress?.Invoke(0.0, $"正在 GPU 硬件压缩 ({codecLabel})…").GetAwaiter().GetResult();

            var lastProgressTick = Environment.TickCount64;
            long firstPts100ns = -1;
            long videoPtsShift100ns = 0;
            long lastOutVideoPts100ns = long.MinValue;
            var videoDone = false;
            var audioDone = !hasAudio;
            var dxgiBufIid = typeof(IMFDXGIBuffer).GUID;
            var tex2dIid = typeof(ID3D11Texture2D).GUID;

            while (!(videoDone && audioDone))
            {
                ct.ThrowIfCancellationRequested();

                uint actualStreamIdx;
                uint flags;
                long timestamp100ns;
                IMFSample* sample = null;
                CheckHr(reader->ReadSample(MfReadWriteAllStreams, 0, &actualStreamIdx, &flags, &timestamp100ns, &sample), "ReadSample");

                try
                {
                    if ((flags & MfSourceReaderFlagEndOfStream) != 0)
                    {
                        if (actualStreamIdx == srcVideoStreamIdx) videoDone = true;
                        else if (hasAudio && actualStreamIdx == srcAudioStreamIdx) audioDone = true;
                        else { videoDone = true; audioDone = true; }
                        continue;
                    }
                    if ((flags & MfSourceReaderFlagStreamTick) != 0 || sample == null)
                    {
                        if (actualStreamIdx == srcVideoStreamIdx) writer->SendStreamTick(outVideoStreamIdx, timestamp100ns);
                        else if (hasAudio && actualStreamIdx == srcAudioStreamIdx) writer->SendStreamTick(outAudioStreamIdx, timestamp100ns);
                        continue;
                    }

                    if (hasAudio && actualStreamIdx == srcAudioStreamIdx)
                    {
                        CheckHr(writer->WriteSample(outAudioStreamIdx, sample), "WriteAudioSample");
                        continue;
                    }
                    if (actualStreamIdx != srcVideoStreamIdx) continue;

                    if (firstPts100ns < 0)
                    {
                        firstPts100ns = timestamp100ns;
                        if (timestamp100ns > 0 && timestamp100ns <= 2_500_000)
                            videoPtsShift100ns = timestamp100ns;
                    }
                    var outTimestamp100ns = Math.Max(0L, timestamp100ns - videoPtsShift100ns);
                    if (lastOutVideoPts100ns != long.MinValue && outTimestamp100ns <= lastOutVideoPts100ns)
                        outTimestamp100ns = lastOutVideoPts100ns + 1;
                    lastOutVideoPts100ns = outTimestamp100ns;

                    IMFMediaBuffer* srcBuf = null;
                    IMFDXGIBuffer* dxgiBuf = null;
                    ID3D11Texture2D* srcTex = null;
                    ID3D11Texture2D* nv12Tex = null;
                    ID3D11VideoProcessorOutputView* vpOutView = null;
                    IMFMediaBuffer* outBuf = null;
                    IMFSample* outSample = null;
                    try
                    {
                        CheckHr(sample->GetBufferByIndex(0, &srcBuf), "GetBufferByIndex");
                        void* dxgiBufPtr = null;
                        CheckHr(d3dDevice->CreateTexture2D(&nv12TexDesc, null, &nv12Tex), "CreateNv12Tex");

                        if (srcBuf->QueryInterface(&dxgiBufIid, &dxgiBufPtr).Succeeded && dxgiBufPtr != null)
                        {
                            dxgiBuf = (IMFDXGIBuffer*)dxgiBufPtr;
                            void* srcTexPtr = null;
                            CheckHr(dxgiBuf->GetResource(&tex2dIid, &srcTexPtr), "GetResource(Texture2D)");
                            srcTex = (ID3D11Texture2D*)srcTexPtr;
                            uint subIdx = 0;
                            dxgiBuf->GetSubresourceIndex(&subIdx);
                            D3D11_TEXTURE2D_DESC srcDesc;
                            srcTex->GetDesc(&srcDesc);

                            if (srcDesc.Format == DXGI_FORMAT.DXGI_FORMAT_NV12 && srcDesc.Width == width && srcDesc.Height == height)
                            {
                                d3dContext->CopySubresourceRegion(
                                    (ID3D11Resource*)nv12Tex, 0, 0, 0, 0,
                                    (ID3D11Resource*)srcTex, subIdx, null);
                            }
                            else
                            {
                                CheckHr(videoDevice->CreateVideoProcessorOutputView((ID3D11Resource*)nv12Tex, vpEnum, &vpOutDesc, &vpOutView), "CreateVpOutView");
                                var srcInDesc = new D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC
                                {
                                    FourCC = 0,
                                    ViewDimension = D3D11_VPIV_DIMENSION.D3D11_VPIV_DIMENSION_TEXTURE2D,
                                };
                                srcInDesc.Anonymous.Texture2D = new D3D11_TEX2D_VPIV { MipSlice = 0, ArraySlice = subIdx };
                                ID3D11VideoProcessorInputView* srcInView = null;
                                try
                                {
                                    CheckHr(videoDevice->CreateVideoProcessorInputView((ID3D11Resource*)srcTex, vpEnum, &srcInDesc, &srcInView), "CreateSrcVpInView");
                                    videoContext->VideoProcessorSetStreamColorSpace(videoProc, 0, &yuvColorSpace);
                                    videoContext->VideoProcessorSetOutputColorSpace(videoProc, &yuvColorSpace);
                                    var inStream = new D3D11_VIDEO_PROCESSOR_STREAM
                                    {
                                        Enable = true,
                                        OutputIndex = 0,
                                        InputFrameOrField = videoFrameIdx,
                                        PastFrames = 0,
                                        FutureFrames = 0,
                                        pInputSurface = srcInView,
                                    };
                                    CheckHr(videoContext->VideoProcessorBlt(videoProc, vpOutView, videoFrameIdx, 1, &inStream), "Nv12CropBlt");
                                    videoFrameIdx++;
                                }
                                finally
                                {
                                    Release(ref srcInView);
                                }
                            }
                        }
                        else
                        {
                            byte* srcData = null;
                            uint maxLen, curLen;
                            CheckHr(srcBuf->Lock(&srcData, &maxLen, &curLen), "LockCpuNv12Buf");
                            try
                            {
                                d3dContext->UpdateSubresource((ID3D11Resource*)nv12Tex, 0, null, srcData, width, width * height * 3 / 2);
                            }
                            finally
                            {
                                srcBuf->Unlock();
                            }
                        }

                        var texIid = typeof(ID3D11Texture2D).GUID;
                        CheckHr(PInvoke.MFCreateDXGISurfaceBuffer(&texIid, (Windows.Win32.System.Com.IUnknown*)nv12Tex, 0, false, &outBuf), "MFCreateDXGISurfaceBuffer");
                        CheckHr(PInvoke.MFCreateSample(&outSample), "MFCreateSample");
                        CheckHr(outSample->AddBuffer(outBuf), "AddBuffer");
                        CheckHr(outSample->SetSampleTime(outTimestamp100ns), "SetSampleTime");
                        if (sample->GetSampleDuration(out var dur).Failed || dur <= 0) dur = defaultSampleDur;
                        CheckHr(outSample->SetSampleDuration(dur), "SetSampleDuration");
                        CheckHr(writer->WriteSample(outVideoStreamIdx, outSample), "WriteVideoSample");
                    }
                    finally
                    {
                        Release(ref outSample);
                        Release(ref outBuf);
                        Release(ref vpOutView);
                        Release(ref nv12Tex);
                        Release(ref srcTex);
                        Release(ref dxgiBuf);
                        Release(ref srcBuf);
                    }

                    if (duration100ns > 0 && progress != null)
                    {
                        var now = Environment.TickCount64;
                        if (now - lastProgressTick >= 120)
                        {
                            lastProgressTick = now;
                            var frac = Math.Clamp((double)outTimestamp100ns / duration100ns, 0.0, 0.99);
                            var pct = (int)Math.Round(frac * 100);
                            progress(frac, $"正在 GPU 硬件压缩 ({codecLabel} {pct}%)…").GetAwaiter().GetResult();
                        }
                    }
                }
                finally
                {
                    Release(ref sample);
                }
            }

            CheckHr(writer->Finalize(), "Finalize");
            Release(ref writer);

            if (!File.Exists(outputPath))
                return null;
            var finalBytes = new FileInfo(outputPath).Length;
            if (finalBytes <= 0)
                return null;

            if (!VideoCompressionPolicy.ShouldKeepCompressedOutput(originalBytes, finalBytes))
            {
                try { File.Delete(outputPath); } catch { }
                success = true;
                progress?.Invoke(1.0, "原视频已紧凑，保留原文件").GetAwaiter().GetResult();
                return new VideoCompressionOutcome(
                    Compressed: false,
                    KeptOriginal: true,
                    OriginalBytes: originalBytes,
                    FinalBytes: originalBytes,
                    OutputPath: inputPath,
                    CodecUsed: codecLabel,
                    UsedHardware: true,
                    Summary: "原视频已足够紧凑，保留原文件以维持最佳画质");
            }

            success = true;
            progress?.Invoke(1.0, "压缩完成").GetAwaiter().GetResult();
            return new VideoCompressionOutcome(
                Compressed: true,
                KeptOriginal: false,
                OriginalBytes: originalBytes,
                FinalBytes: finalBytes,
                OutputPath: outputPath,
                CodecUsed: codecLabel,
                UsedHardware: true,
                Summary: VideoCompressionPolicy.FormatSavings(originalBytes, finalBytes));
        }
        finally
        {
            Release(ref inVideoType);
            Release(ref outVideoType);
            Release(ref writer);
            Release(ref writerAttrs);
            Release(ref nativeAudioType);
            Release(ref currentVideoType);
            Release(ref decodeType);
            Release(ref nativeVideoType);
            Release(ref reader);
            Release(ref readerAttrs);
            Release(ref dxgiManager);
            Release(ref videoProc);
            Release(ref vpEnum);
            Release(ref videoContext);
            Release(ref videoDevice);
            Release(ref multithread);
            Release(ref d3dContext);
            Release(ref d3dDevice);
            if (mfStarted) PInvoke.MFShutdown();
            if (!success)
            {
                try { if (File.Exists(outputPath)) File.Delete(outputPath); } catch { }
            }
        }
    }

    private static bool TryConfigureEncoder(
        IMFSinkWriter* writer,
        VideoCompressionCodec codec,
        uint bitrate,
        uint width,
        uint height,
        uint fpsNum,
        uint fpsDen,
        uint yuvMatrix,
        ref IMFMediaType* outVideoType,
        ref IMFMediaType* inVideoType,
        out uint outStreamIdx)
    {
        outStreamIdx = 0;
        Release(ref outVideoType);
        Release(ref inVideoType);
        IMFMediaType* outMt = null;
        if (PInvoke.MFCreateMediaType(&outMt).Failed || outMt == null) return false;
        outVideoType = outMt;
        outVideoType->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video);
        outVideoType->SetGUID(PInvoke.MF_MT_SUBTYPE, codec == VideoCompressionCodec.Hevc ? MfVideoFormatHevc : PInvoke.MFVideoFormat_H264);
        outVideoType->SetUINT32(PInvoke.MF_MT_AVG_BITRATE, bitrate);
        outVideoType->SetUINT32(PInvoke.MF_MT_INTERLACE_MODE, MfVideoInterlaceProgressive);
        outVideoType->SetUINT64(PInvoke.MF_MT_FRAME_SIZE, PackPair(width, height));
        outVideoType->SetUINT64(PInvoke.MF_MT_FRAME_RATE, PackPair(fpsNum, fpsDen));
        outVideoType->SetUINT64(PInvoke.MF_MT_PIXEL_ASPECT_RATIO, PackPair(1, 1));
        if (codec == VideoCompressionCodec.H264)
            outVideoType->SetUINT32(PInvoke.MF_MT_MPEG2_PROFILE, 100); // H.264 High Profile
        outVideoType->SetUINT32(PInvoke.MF_MT_YUV_MATRIX, yuvMatrix);
        outVideoType->SetUINT32(PInvoke.MF_MT_VIDEO_NOMINAL_RANGE, 2u);

        uint idx;
        if (writer->AddStream(outVideoType, &idx).Failed) return false;

        IMFMediaType* inMt = null;
        if (PInvoke.MFCreateMediaType(&inMt).Failed || inMt == null) return false;
        inVideoType = inMt;
        inVideoType->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video);
        inVideoType->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_NV12);
        inVideoType->SetUINT32(PInvoke.MF_MT_INTERLACE_MODE, MfVideoInterlaceProgressive);
        inVideoType->SetUINT64(PInvoke.MF_MT_FRAME_SIZE, PackPair(width, height));
        inVideoType->SetUINT64(PInvoke.MF_MT_FRAME_RATE, PackPair(fpsNum, fpsDen));
        inVideoType->SetUINT64(PInvoke.MF_MT_PIXEL_ASPECT_RATIO, PackPair(1, 1));
        inVideoType->SetUINT32(PInvoke.MF_MT_YUV_MATRIX, yuvMatrix);
        inVideoType->SetUINT32(PInvoke.MF_MT_VIDEO_NOMINAL_RANGE, 2u);

        if (writer->SetInputMediaType(idx, inVideoType, null).Failed) return false;
        outStreamIdx = idx;
        return true;
    }

    private static uint FindSelectedStreamIndex(IMFSourceReader* reader, Guid targetMajorType)
    {
        for (uint i = 0; i < 16; i++)
        {
            BOOL selected;
            if (reader->GetStreamSelection(i, &selected).Failed || !selected) continue;
            IMFMediaType* mt = null;
            try
            {
                if (reader->GetNativeMediaType(i, 0, &mt).Succeeded && mt != null &&
                    mt->GetGUID(PInvoke.MF_MT_MAJOR_TYPE, out var major).Succeeded && major == targetMajorType)
                    return i;
            }
            finally
            {
                Release(ref mt);
            }
        }
        return targetMajorType == PInvoke.MFMediaType_Video ? 0u : 1u;
    }

    private static (uint High, uint Low) GetUInt64Pair(IMFMediaType* mt, Guid key)
    {
        CheckHr(mt->GetUINT64(key, out var packed), "GetUINT64");
        return ((uint)(packed >> 32), (uint)(packed & 0xFFFFFFFF));
    }

    private static (uint High, uint Low) GetUInt64PairOrDefault(IMFMediaType* mt, Guid key, uint defHigh, uint defLow)
    {
        if (mt->GetUINT64(key, out var packed).Failed) return (defHigh, defLow);
        return ((uint)(packed >> 32), (uint)(packed & 0xFFFFFFFF));
    }

    private static ulong PackPair(uint high, uint low) => ((ulong)high << 32) | low;

    private static void CheckHr(HRESULT hr, string op)
    {
        if (hr.Failed) throw new COMException($"Windows GPU 压缩失败（{op}: 0x{(uint)hr.Value:X8}）", hr.Value);
    }

    private static void Release<T>(ref T* ptr) where T : unmanaged
    {
        if (ptr != null)
        {
            ((Windows.Win32.System.Com.IUnknown*)ptr)->Release();
            ptr = null;
        }
    }
}
