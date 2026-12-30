using System.Runtime.InteropServices;
using BiliDownload.Core;
using Windows.Win32;
using Windows.Win32.Foundation;
using Windows.Win32.Graphics.Direct2D;
using Windows.Win32.Graphics.Direct2D.Common;
using Windows.Win32.Graphics.Direct3D;
using Windows.Win32.Graphics.Direct3D11;
using Windows.Win32.Graphics.DirectWrite;
using Windows.Win32.Graphics.Dxgi;
using Windows.Win32.Graphics.Dxgi.Common;
using Windows.Win32.Media.MediaFoundation;
using Windows.Win32.System.Com.StructuredStorage;

namespace BiliDownload_Windows.Services;

/// <summary>
/// Pure Windows native GPU hardware danmaku burner:
/// Media Foundation SourceReader (DXVA/D3D11VA HW Decode + GPU NV12->BGRA)
/// -> D3D11 Texture + Direct2D / DirectWrite GPU Vector Danmaku Overlay (with native full-color Emoji)
/// -> Media Foundation SinkWriter (HW H.264 Encode + zero-reencode compressed audio pass-through).
/// Zero external binary dependencies.
/// </summary>
internal static unsafe class WindowsGpuDanmakuBurner
{
    private const uint MfReadWriteFirstVideoStream = 0xFFFFFFFC;
    private const uint MfReadWriteFirstAudioStream = 0xFFFFFFFD;
    private const uint MfReadWriteAllStreams = 0xFFFFFFFE;
    private const uint MfReadWriteMediaSource = 0xFFFFFFFF;
    private const uint MfSourceReaderFlagEndOfStream = 0x00000002;
    private const uint MfSourceReaderFlagStreamTick = 0x00000100;
    private const uint MfVideoInterlaceProgressive = 2;
    // MF_MPEG4SINK_MOOV_BEFORE_MDAT: places MP4 moov atom before mdat (faststart) for instant seeking/playback.
    private static readonly Guid MfMpeg4SinkMoovBeforeMdat = new("276d20a7-52f6-4090-9a0e-b363c9b29a8e");

    private static readonly Lazy<bool> ProbeResult = new(ProbeHardwareSupport);
    public static bool IsAvailable => ProbeResult.Value;

    private static bool ProbeHardwareSupport()
    {
        ID3D11Device* device = null;
        ID3D11DeviceContext* context = null;
        var mfStarted = false;
        try
        {
            if (PInvoke.MFStartup(PInvoke.MF_VERSION, 0).Failed) return false;
            mfStarted = true;
            var levels = stackalloc D3D_FEATURE_LEVEL[]
            {
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_11_1,
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_11_0,
                D3D_FEATURE_LEVEL.D3D_FEATURE_LEVEL_10_1,
            };
            D3D_FEATURE_LEVEL chosen;
            var hr = PInvoke.D3D11CreateDevice(
                null,
                D3D_DRIVER_TYPE.D3D_DRIVER_TYPE_HARDWARE,
                HMODULE.Null,
                D3D11_CREATE_DEVICE_FLAG.D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_FLAG.D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                levels,
                3,
                7, // D3D11_SDK_VERSION
                &device,
                &chosen,
                &context);
            if (hr.Failed || device == null) return false;
            var vdIid = typeof(ID3D11VideoDevice).GUID;
            void* vdPtr = null;
            var hasVideo = device->QueryInterface(&vdIid, &vdPtr).Succeeded && vdPtr != null;
            if (vdPtr != null) ((Windows.Win32.System.Com.IUnknown*)vdPtr)->Release();
            return hasVideo;
        }
        catch (Exception)
        {
            return false;
        }
        finally
        {
            Release(ref context);
            Release(ref device);
            if (mfStarted) PInvoke.MFShutdown();
        }
    }

    public static Task BurnAsync(
        string inputMp4,
        string outputMp4,
        IReadOnlyList<DanmakuComment> comments,
        DanmakuStyleSettings style,
        Func<double?, bool, Task>? progress,
        CancellationToken ct)
    {
        return Task.Run(() => BurnSync(inputMp4, outputMp4, comments, style, progress, ct), ct);
    }

    private static void BurnSync(
        string inputMp4,
        string outputMp4,
        IReadOnlyList<DanmakuComment> comments,
        DanmakuStyleSettings style,
        Func<double?, bool, Task>? progress,
        CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var mfStarted = false;
        ID3D11Device* d3dDevice = null;
        ID3D11DeviceContext* d3dContext = null;
        ID3D11Multithread* multithread = null;
        ID3D11VideoDevice* videoDevice = null;
        ID3D11VideoContext* videoContext = null;
        ID3D11VideoProcessorEnumerator* vpEnum = null;
        ID3D11VideoProcessor* videoProc = null;
        ID3D11VideoProcessorInputView* vpInView = null;
        ID3D11VideoProcessorOutputView* vpRenderOutView = null;
        IMFDXGIDeviceManager* dxgiManager = null;
        IMFAttributes* readerAttrs = null;
        IMFSourceReader* reader = null;
        IMFMediaType* nativeVideoType = null;
        IMFMediaType* rgb32Type = null;
        IMFMediaType* currentVideoType = null;
        IMFMediaType* nativeAudioType = null;
        IMFAttributes* writerAttrs = null;
        IMFSinkWriter* writer = null;
        IMFMediaType* outVideoType = null;
        IMFMediaType* inVideoType = null;
        ID3D11Texture2D* renderTex = null;
        IDXGISurface* renderSurface = null;
        ID2D1Factory* d2dFactory = null;
        ID2D1RenderTarget* d2dRt = null;
        ID2D1SolidColorBrush* fillBrush = null;
        ID2D1SolidColorBrush* strokeBrush = null;
        ID2D1PathGeometry* thumbsUpGeom = null;
        ID2D1GradientStopCollection* vipStops = null;
        ID2D1LinearGradientBrush* vipBrush = null;
        IDWriteFactory* dwriteFactory = null;
        var formatCache = new Dictionary<(int FontPx, bool Bold, string FontFamily), nint>();
        var basGeomCache = new Dictionary<int, (nint Geom, int EndMs)>();
        var basEvictKeys = new List<int>(16);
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

            // Create SourceReader with pure GPU DXVA/D3D11VA hardware decode -> native NV12.
            // IMPORTANT: Do NOT set MF_SOURCE_READER_ENABLE_ADVANCED_VIDEO_PROCESSING here — Media Foundation's
            // Video Processor MFT defaults unspecified frame rates to 30fps and resamples 24fps/60fps sources via
            // nearest-neighbor frame duplication/dropping, causing visible periodic stuttering.
            CheckHr(PInvoke.MFCreateAttributes(&readerAttrs, 3), "MFCreateAttributes(reader)");
            CheckHr(readerAttrs->SetUnknown(PInvoke.MF_SOURCE_READER_D3D_MANAGER, (Windows.Win32.System.Com.IUnknown*)dxgiManager), "SetD3DManager");
            CheckHr(readerAttrs->SetUINT32(PInvoke.MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, 1), "SetReaderHwTransforms");

            fixed (char* pInput = inputMp4)
            {
                CheckHr(PInvoke.MFCreateSourceReaderFromURL(pInput, readerAttrs, &reader), "MFCreateSourceReaderFromURL");
            }

            // Configure video stream -> native NV12 (hardware decoder output, zero frame-rate resampling).
            CheckHr(reader->SetStreamSelection(MfReadWriteAllStreams, false), "DeselectAll");
            CheckHr(reader->SetStreamSelection(MfReadWriteFirstVideoStream, true), "SelectVideo");
            CheckHr(reader->GetNativeMediaType(MfReadWriteFirstVideoStream, 0, &nativeVideoType), "GetNativeVideoType");

            // Resolve true source frame rate from nativeVideoType and MP4 stts ground truth BEFORE setting decode type.
            var (nativeFpsNum, nativeFpsDen) = GetUInt64PairOrDefault(nativeVideoType, PInvoke.MF_MT_FRAME_RATE, 0, 0);
            uint fpsNum = nativeFpsNum, fpsDen = nativeFpsDen;
            if (Mp4FrameRateProbe.TryReadVideoFrameRate(inputMp4, out var mp4FpsNum, out var mp4FpsDen))
            {
                var nativeValid = nativeFpsNum > 0 && nativeFpsDen > 0;
                var nativeRate = nativeValid ? (double)nativeFpsNum / nativeFpsDen : 0.0;
                var mp4Rate = (double)mp4FpsNum / mp4FpsDen;
                // Prefer MP4 stts when native metadata is absent or suspiciously defaulted to 30fps on a non-30fps stream.
                if (!nativeValid || nativeRate < 5.0 || nativeRate > 240.0 ||
                    (Math.Abs(nativeRate - 30.0) < 0.05 && Math.Abs(mp4Rate - 30.0) > 0.5))
                {
                    fpsNum = mp4FpsNum;
                    fpsDen = mp4FpsDen;
                }
            }
            if (fpsNum == 0 || fpsDen == 0) { fpsNum = 30; fpsDen = 1; }

            CheckHr(PInvoke.MFCreateMediaType(&rgb32Type), "MFCreateMediaType(nv12)");
            CheckHr(rgb32Type->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video), "SetMajorVideo");
            CheckHr(rgb32Type->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_NV12), "SetSubtypeNv12");
            var readerUsesNv12 = reader->SetCurrentMediaType(MfReadWriteFirstVideoStream, null, rgb32Type).Succeeded;
            if (!readerUsesNv12)
            {
                CheckHr(rgb32Type->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_ARGB32), "SetSubtypeArgb32");
                if (reader->SetCurrentMediaType(MfReadWriteFirstVideoStream, null, rgb32Type).Failed)
                {
                    CheckHr(rgb32Type->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_RGB32), "SetSubtypeRgb32");
                    CheckHr(reader->SetCurrentMediaType(MfReadWriteFirstVideoStream, null, rgb32Type), "SetReaderRgb32");
                }
            }
            CheckHr(reader->GetCurrentMediaType(MfReadWriteFirstVideoStream, &currentVideoType), "GetCurrentVideoType");

            var (width, height) = GetUInt64Pair(currentVideoType, PInvoke.MF_MT_FRAME_SIZE);
            if (width == 0 || height == 0) throw new BiliException("无法读取视频分辨率。");
            if ((width & 1) != 0 || (height & 1) != 0) throw new BiliException("奇数分辨率视频将自动回退至兼容编码器。");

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

            // Detect actual video stream index & optional audio stream index
            uint srcVideoStreamIdx = FindSelectedStreamIndex(reader, PInvoke.MFMediaType_Video);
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

            // Pre-layout all danmaku in exact real video resolution
            var placed = DanmakuLayoutEngine.Layout(comments, (int)width, (int)height, style);
            if (placed.Count == 0) throw new BiliException("没有可渲染的弹幕内容。");

            // Create SinkWriter with GPU hardware H.264 encoder + faststart moov placement
            CheckHr(PInvoke.MFCreateAttributes(&writerAttrs, 5), "MFCreateAttributes(writer)");
            CheckHr(writerAttrs->SetUnknown(PInvoke.MF_SINK_WRITER_D3D_MANAGER, (Windows.Win32.System.Com.IUnknown*)dxgiManager), "SetWriterD3DManager");
            CheckHr(writerAttrs->SetUINT32(PInvoke.MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, 1), "SetWriterHwTransforms");
            CheckHr(writerAttrs->SetUINT32(PInvoke.MF_SINK_WRITER_DISABLE_THROTTLING, 1), "SetDisableThrottling");
            writerAttrs->SetUINT32(MfMpeg4SinkMoovBeforeMdat, 1);

            fixed (char* pOutput = outputMp4)
            {
                CheckHr(PInvoke.MFCreateSinkWriterFromURL(pOutput, null, writerAttrs, &writer), "MFCreateSinkWriterFromURL");
            }

            // Output video stream: H.264 (matched to measured source bitrate & burn profile for compact size + crisp danmaku)
            var inputBytes = new FileInfo(inputMp4).Length;
            var measuredSourceBitrate = DanmakuBurnBitrate.MeasureSourceVideoBitrateBps(
                inputBytes, duration100ns / 10L, srcBitrate, srcAudioBitrate, hasAudio);
            var fps = fpsDen > 0 ? (double)fpsNum / fpsDen : 30.0;
            var burnProfile = DanmakuBurnBitrate.DetectProfile(placed);
            var targetBitrate = DanmakuBurnBitrate.ComputeTargetBitrate(width, height, fps, measuredSourceBitrate, srcCodecName, burnProfile);
            CheckHr(PInvoke.MFCreateMediaType(&outVideoType), "MFCreateMediaType(outVideo)");
            CheckHr(outVideoType->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video), "OutMajorVideo");
            CheckHr(outVideoType->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_H264), "OutSubtypeH264");
            CheckHr(outVideoType->SetUINT32(PInvoke.MF_MT_AVG_BITRATE, targetBitrate), "OutBitrate");
            CheckHr(outVideoType->SetUINT32(PInvoke.MF_MT_INTERLACE_MODE, MfVideoInterlaceProgressive), "OutProgressive");
            CheckHr(outVideoType->SetUINT64(PInvoke.MF_MT_FRAME_SIZE, PackPair(width, height)), "OutFrameSize");
            CheckHr(outVideoType->SetUINT64(PInvoke.MF_MT_FRAME_RATE, PackPair(fpsNum, fpsDen)), "OutFrameRate");
            CheckHr(outVideoType->SetUINT64(PInvoke.MF_MT_PIXEL_ASPECT_RATIO, PackPair(1, 1)), "OutPAR");
            // Prefer H.264 High Profile (100, CABAC) for ~25% smaller output at equal quality
            outVideoType->SetUINT32(PInvoke.MF_MT_MPEG2_PROFILE, 100);
            var yuvMatrix = height >= 720 ? 1u /* BT.709 */ : 2u /* BT.601 */;
            outVideoType->SetUINT32(PInvoke.MF_MT_YUV_MATRIX, yuvMatrix);
            outVideoType->SetUINT32(PInvoke.MF_MT_VIDEO_NOMINAL_RANGE, 2u /* 16-235 studio */);

            uint outVideoStreamIdx;
            CheckHr(writer->AddStream(outVideoType, &outVideoStreamIdx), "AddVideoStream");

            // Input video stream to SinkWriter: NV12 (native GPU format for NVENC / QuickSync / AMF / MS H.264 MFT)
            CheckHr(PInvoke.MFCreateMediaType(&inVideoType), "MFCreateMediaType(inVideo)");
            CheckHr(inVideoType->SetGUID(PInvoke.MF_MT_MAJOR_TYPE, PInvoke.MFMediaType_Video), "InMajorVideo");
            CheckHr(inVideoType->SetGUID(PInvoke.MF_MT_SUBTYPE, PInvoke.MFVideoFormat_NV12), "InSubtypeNv12");
            CheckHr(inVideoType->SetUINT32(PInvoke.MF_MT_INTERLACE_MODE, MfVideoInterlaceProgressive), "InProgressive");
            CheckHr(inVideoType->SetUINT64(PInvoke.MF_MT_FRAME_SIZE, PackPair(width, height)), "InFrameSize");
            CheckHr(inVideoType->SetUINT64(PInvoke.MF_MT_FRAME_RATE, PackPair(fpsNum, fpsDen)), "InFrameRate");
            CheckHr(inVideoType->SetUINT64(PInvoke.MF_MT_PIXEL_ASPECT_RATIO, PackPair(1, 1)), "InPAR");
            inVideoType->SetUINT32(PInvoke.MF_MT_YUV_MATRIX, yuvMatrix);
            inVideoType->SetUINT32(PInvoke.MF_MT_VIDEO_NOMINAL_RANGE, 2u /* 16-235 studio */);
            CheckHr(writer->SetInputMediaType(outVideoStreamIdx, inVideoType, null), "SetVideoInputType");

            // Audio stream: direct compressed pass-through (zero audio re-encoding!)
            uint outAudioStreamIdx = uint.MaxValue;
            if (hasAudio && nativeAudioType != null)
            {
                if (writer->AddStream(nativeAudioType, &outAudioStreamIdx).Succeeded &&
                    writer->SetInputMediaType(outAudioStreamIdx, nativeAudioType, null).Succeeded)
                {
                    // Stream copy ready
                }
                else
                {
                    hasAudio = false;
                    reader->SetStreamSelection(MfReadWriteFirstAudioStream, false);
                }
            }

            // Create GPU render-target D3D11 texture + Direct2D / DirectWrite resources
            var texDesc = new D3D11_TEXTURE2D_DESC
            {
                Width = width,
                Height = height,
                MipLevels = 1,
                ArraySize = 1,
                Format = DXGI_FORMAT.DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc = new DXGI_SAMPLE_DESC { Count = 1, Quality = 0 },
                Usage = D3D11_USAGE.D3D11_USAGE_DEFAULT,
                BindFlags = D3D11_BIND_FLAG.D3D11_BIND_RENDER_TARGET | D3D11_BIND_FLAG.D3D11_BIND_SHADER_RESOURCE,
                CPUAccessFlags = 0,
                MiscFlags = 0,
            };
            CheckHr(d3dDevice->CreateTexture2D(&texDesc, null, &renderTex), "CreateTexture2D");

            var dxgiSurfIid = typeof(IDXGISurface).GUID;
            void* surfPtr = null;
            CheckHr(renderTex->QueryInterface(&dxgiSurfIid, &surfPtr), "QueryIDXGISurface");
            renderSurface = (IDXGISurface*)surfPtr;

            var d2dFactoryIid = typeof(ID2D1Factory).GUID;
            void* d2dPtr = null;
            var d2dOpts = new D2D1_FACTORY_OPTIONS { debugLevel = D2D1_DEBUG_LEVEL.D2D1_DEBUG_LEVEL_NONE };
            CheckHr(PInvoke.D2D1CreateFactory(D2D1_FACTORY_TYPE.D2D1_FACTORY_TYPE_SINGLE_THREADED, &d2dFactoryIid, &d2dOpts, &d2dPtr), "D2D1CreateFactory");
            d2dFactory = (ID2D1Factory*)d2dPtr;

            var rtProps = new D2D1_RENDER_TARGET_PROPERTIES
            {
                type = D2D1_RENDER_TARGET_TYPE.D2D1_RENDER_TARGET_TYPE_HARDWARE,
                pixelFormat = new D2D1_PIXEL_FORMAT
                {
                    format = DXGI_FORMAT.DXGI_FORMAT_B8G8R8A8_UNORM,
                    alphaMode = D2D1_ALPHA_MODE.D2D1_ALPHA_MODE_IGNORE,
                },
                dpiX = 96f,
                dpiY = 96f,
                usage = D2D1_RENDER_TARGET_USAGE.D2D1_RENDER_TARGET_USAGE_NONE,
                minLevel = D2D1_FEATURE_LEVEL.D2D1_FEATURE_LEVEL_DEFAULT,
            };
            CheckHr(d2dFactory->CreateDxgiSurfaceRenderTarget(renderSurface, &rtProps, &d2dRt), "CreateDxgiSurfaceRenderTarget");

            var white = new D2D1_COLOR_F { r = 1f, g = 1f, b = 1f, a = 1f };
            var black = new D2D1_COLOR_F { r = 0f, g = 0f, b = 0f, a = 1f };
            CheckHr(d2dRt->CreateSolidColorBrush(&white, null, &fillBrush), "CreateFillBrush");
            CheckHr(d2dRt->CreateSolidColorBrush(&black, null, &strokeBrush), "CreateStrokeBrush");
            thumbsUpGeom = CreateThumbsUpGeometry(d2dFactory);
            var vipAlpha = Math.Clamp(style.Opacity, 0.25f, 1f);
            var stops = stackalloc D2D1_GRADIENT_STOP[]
            {
                new D2D1_GRADIENT_STOP { position = 0.0f, color = ColorFromRgb(DanmakuLayoutEngine.VipPinkStartRgb, vipAlpha) },
                new D2D1_GRADIENT_STOP { position = 0.55f, color = ColorFromRgb(DanmakuLayoutEngine.VipPinkMidRgb, vipAlpha) },
                new D2D1_GRADIENT_STOP { position = 1.0f, color = ColorFromRgb(DanmakuLayoutEngine.VipPinkEndRgb, vipAlpha) },
            };
            CheckHr(d2dRt->CreateGradientStopCollection(stops, 3, D2D1_GAMMA.D2D1_GAMMA_2_2, D2D1_EXTEND_MODE.D2D1_EXTEND_MODE_CLAMP, &vipStops), "CreateVipStops");
            var gradProps = new D2D1_LINEAR_GRADIENT_BRUSH_PROPERTIES
            {
                startPoint = new D2D_POINT_2F { x = 0f, y = 0f },
                endPoint = new D2D_POINT_2F { x = 200f, y = 0f },
            };
            CheckHr(d2dRt->CreateLinearGradientBrush(&gradProps, null, vipStops, &vipBrush), "CreateVipBrush");

            var dwIid = typeof(IDWriteFactory).GUID;
            void* dwUnk = null;
            CheckHr(PInvoke.DWriteCreateFactory(DWRITE_FACTORY_TYPE.DWRITE_FACTORY_TYPE_SHARED, &dwIid, &dwUnk), "DWriteCreateFactory");
            dwriteFactory = (IDWriteFactory*)dwUnk;

            // Create D3D11 VideoProcessor for 100% GPU BGRA (Direct2D renderTex) -> NV12 conversion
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

            var vpInDesc = new D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC
            {
                FourCC = 0,
                ViewDimension = D3D11_VPIV_DIMENSION.D3D11_VPIV_DIMENSION_TEXTURE2D,
            };
            vpInDesc.Anonymous.Texture2D = new D3D11_TEX2D_VPIV { MipSlice = 0, ArraySlice = 0 };
            CheckHr(videoDevice->CreateVideoProcessorInputView((ID3D11Resource*)renderTex, vpEnum, &vpInDesc, &vpInView), "CreateVideoProcessorInputView");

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
            CheckHr(videoDevice->CreateVideoProcessorOutputView((ID3D11Resource*)renderTex, vpEnum, &vpOutDesc, &vpRenderOutView), "CreateVpRenderOutView");

            var srcCopyBox = new D3D11_BOX { left = 0, top = 0, front = 0, right = width, bottom = height, back = 1 };
            var activeRect = new RECT { left = 0, top = 0, right = (int)width, bottom = (int)height };
            var isHdColor = height >= 720;
            var yuvColorSpace = new D3D11_VIDEO_PROCESSOR_COLOR_SPACE
            {
                // bit 2: YCbCr_Matrix (1=BT.709, 0=BT.601); bits 4-5: Nominal_Range (1=16-235 studio)
                _bitfield = (isHdColor ? 0x04u : 0x00u) | 0x10u,
            };
            var rgbColorSpace = new D3D11_VIDEO_PROCESSOR_COLOR_SPACE
            {
                // bit 1: RGB_Range (0=full 0-255); bits 4-5: Nominal_Range (2=0-255 full)
                _bitfield = 0x20u,
            };
            videoContext->VideoProcessorSetStreamSourceRect(videoProc, 0, true, &activeRect);
            videoContext->VideoProcessorSetStreamDestRect(videoProc, 0, true, &activeRect);
            videoContext->VideoProcessorSetOutputTargetRect(videoProc, true, &activeRect);

            var defaultSampleDur = (long)(10_000_000UL * fpsDen / fpsNum);
            if (defaultSampleDur <= 0) defaultSampleDur = 333_333;
            uint videoFrameIdx = 0;

            var defaultFontFamily = string.IsNullOrWhiteSpace(style.FontFamily) ? "Microsoft YaHei UI" : style.FontFamily;

            IDWriteTextFormat* GetOrCreateFormat(int fontPx, bool bold, string? customFamily = null)
            {
                var family = string.IsNullOrWhiteSpace(customFamily) ? defaultFontFamily : customFamily.Trim();
                var key = (fontPx, bold, family);
                if (formatCache.TryGetValue(key, out var existing)) return (IDWriteTextFormat*)existing;
                IDWriteTextFormat* fmt = null;
                fixed (char* pFont = family)
                fixed (char* pLocale = "zh-CN")
                {
                    var hr = dwriteFactory->CreateTextFormat(
                        pFont,
                        null,
                        bold ? DWRITE_FONT_WEIGHT.DWRITE_FONT_WEIGHT_BOLD : DWRITE_FONT_WEIGHT.DWRITE_FONT_WEIGHT_NORMAL,
                        DWRITE_FONT_STYLE.DWRITE_FONT_STYLE_NORMAL,
                        DWRITE_FONT_STRETCH.DWRITE_FONT_STRETCH_NORMAL,
                        fontPx,
                        pLocale,
                        &fmt);
                    if (hr.Failed && !string.Equals(family, defaultFontFamily, StringComparison.Ordinal))
                    {
                        return GetOrCreateFormat(fontPx, bold, null);
                    }
                    CheckHr(hr, "CreateTextFormat");
                }
                fmt->SetWordWrapping(DWRITE_WORD_WRAPPING.DWRITE_WORD_WRAPPING_NO_WRAP);
                formatCache[key] = (nint)fmt;
                return fmt;
            }

            static D2D_MATRIX_3X2_F MakeIdentityTransform() => new()
            {
                Anonymous = new D2D_MATRIX_3X2_F._Anonymous_e__Union
                {
                    Anonymous1 = new D2D_MATRIX_3X2_F._Anonymous_e__Union._Anonymous1_e__Struct
                    {
                        m11 = 1f, m12 = 0f,
                        m21 = 0f, m22 = 1f,
                        dx = 0f, dy = 0f,
                    }
                }
            };

            CheckHr(writer->BeginWriting(), "BeginWriting");
            progress?.Invoke(0.0, true).GetAwaiter().GetResult();

            var cursor = 0;
            var activeBuffer = new List<(int Index, PlacedDanmaku Item)>(64);
            var lastProgressTick = Environment.TickCount64;
            long firstPts100ns = -1;
            long videoPtsShift100ns = 0;
            long lastOutVideoPts100ns = long.MinValue;
            var videoDone = false;
            var audioDone = !hasAudio;
            var dxgiBufIid = typeof(IMFDXGIBuffer).GUID;
            var tex2dIid = typeof(ID3D11Texture2D).GUID;
            var buf2dIid = typeof(IMF2DBuffer).GUID;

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

                    // Audio stream -> zero-reencode direct pass-through
                    if (hasAudio && actualStreamIdx == srcAudioStreamIdx)
                    {
                        CheckHr(writer->WriteSample(outAudioStreamIdx, sample), "WriteAudioSample");
                        continue;
                    }
                    if (actualStreamIdx != srcVideoStreamIdx) continue;

                    // Normalize small positive startup B-frame composition delay (e.g. +133ms ctts on Bilibili MP4s)
                    // so video starts cleanly at t=0 without a frozen multi-frame lead-in.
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

                    var ptsMs = (int)(outTimestamp100ns / 10_000L);
                    while (cursor < placed.Count && placed[cursor].EndMs <= ptsMs) cursor++;
                    activeBuffer.Clear();
                    for (var i = cursor; i < placed.Count && placed[i].StartMs <= ptsMs; i++)
                    {
                        if (placed[i].EndMs > ptsMs) activeBuffer.Add((i, placed[i]));
                    }
                    if (basGeomCache.Count > 0)
                    {
                        basEvictKeys.Clear();
                        foreach (var kv in basGeomCache)
                        {
                            if (kv.Value.EndMs <= ptsMs) basEvictKeys.Add(kv.Key);
                        }
                        foreach (var key in basEvictKeys)
                        {
                            var ptr = basGeomCache[key].Geom;
                            if (ptr != 0) ((ID2D1PathGeometry*)ptr)->Release();
                            basGeomCache.Remove(key);
                        }
                    }

                    IMFMediaBuffer* srcBuf = null;
                    IMFDXGIBuffer* dxgiBuf = null;
                    ID3D11Texture2D* srcTex = null;
                    ID3D11Texture2D* nv12Tex = null;
                    ID3D11VideoProcessorOutputView* vpOutView = null;
                    IMFMediaBuffer* outBuf = null;
                    IMFSample* outSample = null;
                    try
                    {
                        var directNv12Ready = false;
                        CheckHr(sample->GetBufferByIndex(0, &srcBuf), "GetBufferByIndex");
                        void* dxgiBufPtr = null;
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

                            // Fast path: frames with zero active danmaku on native NV12 GPU surfaces bypass RGB/D2D entirely.
                            if (activeBuffer.Count == 0 && srcDesc.Format == DXGI_FORMAT.DXGI_FORMAT_NV12)
                            {
                                CheckHr(d3dDevice->CreateTexture2D(&nv12TexDesc, null, &nv12Tex), "CreateNv12Tex(Direct)");
                                if (srcDesc.Width == width && srcDesc.Height == height)
                                {
                                    d3dContext->CopySubresourceRegion(
                                        (ID3D11Resource*)nv12Tex, 0, 0, 0, 0,
                                        (ID3D11Resource*)srcTex, subIdx, null);
                                }
                                else
                                {
                                    CheckHr(videoDevice->CreateVideoProcessorOutputView((ID3D11Resource*)nv12Tex, vpEnum, &vpOutDesc, &vpOutView), "CreateVpOutView(Direct)");
                                    var srcInDesc = new D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC
                                    {
                                        FourCC = 0,
                                        ViewDimension = D3D11_VPIV_DIMENSION.D3D11_VPIV_DIMENSION_TEXTURE2D,
                                    };
                                    srcInDesc.Anonymous.Texture2D = new D3D11_TEX2D_VPIV { MipSlice = 0, ArraySlice = subIdx };
                                    ID3D11VideoProcessorInputView* srcInView = null;
                                    try
                                    {
                                        CheckHr(videoDevice->CreateVideoProcessorInputView((ID3D11Resource*)srcTex, vpEnum, &srcInDesc, &srcInView), "CreateSrcVpInView(Direct)");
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
                                        CheckHr(videoContext->VideoProcessorBlt(videoProc, vpOutView, videoFrameIdx, 1, &inStream), "DirectNv12CropBlt");
                                        videoFrameIdx++;
                                    }
                                    finally
                                    {
                                        Release(ref srcInView);
                                    }
                                }
                                directNv12Ready = true;
                            }
                            else if (srcDesc.Format == DXGI_FORMAT.DXGI_FORMAT_B8G8R8A8_UNORM &&
                                srcDesc.Width >= width &&
                                srcDesc.Height >= height)
                            {
                                d3dContext->CopySubresourceRegion(
                                    (ID3D11Resource*)renderTex, 0, 0, 0, 0,
                                    (ID3D11Resource*)srcTex, subIdx, &srcCopyBox);
                            }
                            else
                            {
                                // Format/alignment conversion on GPU (NV12 -> B8G8R8A8_UNORM with exact activeRect crop)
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
                                    videoContext->VideoProcessorSetStreamColorSpace(videoProc, 0,
                                        srcDesc.Format == DXGI_FORMAT.DXGI_FORMAT_NV12 ? &yuvColorSpace : &rgbColorSpace);
                                    videoContext->VideoProcessorSetOutputColorSpace(videoProc, &rgbColorSpace);
                                    var inStream = new D3D11_VIDEO_PROCESSOR_STREAM
                                    {
                                        Enable = true,
                                        OutputIndex = 0,
                                        InputFrameOrField = videoFrameIdx,
                                        PastFrames = 0,
                                        FutureFrames = 0,
                                        pInputSurface = srcInView,
                                    };
                                    CheckHr(videoContext->VideoProcessorBlt(videoProc, vpRenderOutView, videoFrameIdx, 1, &inStream), "SrcVideoProcessorBlt");
                                }
                                finally
                                {
                                    Release(ref srcInView);
                                }
                            }
                        }
                        else
                        {
                            // Fallback: CPU-mapped buffer (NV12 or RGB32)
                            if (readerUsesNv12)
                            {
                                CheckHr(d3dDevice->CreateTexture2D(&nv12TexDesc, null, &nv12Tex), "CreateNv12Tex(Cpu)");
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
                                if (activeBuffer.Count == 0)
                                {
                                    directNv12Ready = true;
                                }
                                else
                                {
                                    var srcInDesc = new D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC
                                    {
                                        FourCC = 0,
                                        ViewDimension = D3D11_VPIV_DIMENSION.D3D11_VPIV_DIMENSION_TEXTURE2D,
                                    };
                                    srcInDesc.Anonymous.Texture2D = new D3D11_TEX2D_VPIV { MipSlice = 0, ArraySlice = 0 };
                                    ID3D11VideoProcessorInputView* srcInView = null;
                                    try
                                    {
                                        CheckHr(videoDevice->CreateVideoProcessorInputView((ID3D11Resource*)nv12Tex, vpEnum, &srcInDesc, &srcInView), "CreateCpuNv12InView");
                                        videoContext->VideoProcessorSetStreamColorSpace(videoProc, 0, &yuvColorSpace);
                                        videoContext->VideoProcessorSetOutputColorSpace(videoProc, &rgbColorSpace);
                                        var inStream = new D3D11_VIDEO_PROCESSOR_STREAM
                                        {
                                            Enable = true,
                                            OutputIndex = 0,
                                            InputFrameOrField = videoFrameIdx,
                                            PastFrames = 0,
                                            FutureFrames = 0,
                                            pInputSurface = srcInView,
                                        };
                                        CheckHr(videoContext->VideoProcessorBlt(videoProc, vpRenderOutView, videoFrameIdx, 1, &inStream), "CpuNv12ToRgbBlt");
                                    }
                                    finally
                                    {
                                        Release(ref srcInView);
                                        Release(ref nv12Tex);
                                    }
                                }
                            }
                            else
                            {
                                byte* srcData = null;
                                uint maxLen, curLen;
                                CheckHr(srcBuf->Lock(&srcData, &maxLen, &curLen), "LockSrcBuf");
                                try
                                {
                                    d3dContext->UpdateSubresource((ID3D11Resource*)renderTex, 0, null, srcData, width * 4, width * height * 4);
                                }
                                finally
                                {
                                    srcBuf->Unlock();
                                }
                            }
                        }

                        if (!directNv12Ready && activeBuffer.Count > 0)
                        {
                            d2dRt->BeginDraw();
                            var identity = MakeIdentityTransform();
                            for (var k = 0; k < activeBuffer.Count; k++)
                            {
                                var (placedIdx, dm) = activeBuffer[k];
                                if (dm.BasPath is { } bp)
                                {
                                    var st = dm.SampleBasState(ptsMs);
                                    if (st.Alpha <= 0.005f) continue;
                                    ID2D1PathGeometry* geom = null;
                                    if (basGeomCache.TryGetValue(placedIdx, out var cached))
                                    {
                                        geom = (ID2D1PathGeometry*)cached.Geom;
                                    }
                                    else
                                    {
                                        geom = CreateBasPathGeometry(d2dFactory, bp.SvgPathData);
                                        if (geom != null) basGeomCache[placedIdx] = ((nint)geom, dm.EndMs);
                                    }
                                    if (geom == null) continue;

                                    float renderW = bp.WidthValue > 0f
                                        ? (bp.WidthPercent ? bp.WidthValue * width : bp.WidthValue * (width / 1280f))
                                        : 0f;
                                    float renderH = bp.HeightValue > 0f
                                        ? (bp.HeightPercent ? bp.HeightValue * height : bp.HeightValue * (height / 720f))
                                        : 0f;
                                    float vbScaleX, vbScaleY;
                                    if (bp.ViewBoxWidth > 0f && bp.ViewBoxHeight > 0f)
                                    {
                                        if (renderW > 0f && renderH <= 0f) renderH = renderW * (bp.ViewBoxHeight / bp.ViewBoxWidth);
                                        else if (renderH > 0f && renderW <= 0f) renderW = renderH * (bp.ViewBoxWidth / bp.ViewBoxHeight);
                                        else if (renderW <= 0f && renderH <= 0f) { renderW = width; renderH = height; }
                                        vbScaleX = renderW / bp.ViewBoxWidth;
                                        vbScaleY = renderH / bp.ViewBoxHeight;
                                    }
                                    else
                                    {
                                        vbScaleX = width / 1280f;
                                        vbScaleY = height / 720f;
                                    }
                                    var cosY = MathF.Cos(st.RotateYDeg * (MathF.PI / 180f));
                                    if (MathF.Abs(cosY) < 0.005f) continue;
                                    var sx = vbScaleX * st.Scale * cosY;
                                    var sy = vbScaleY * st.Scale;
                                    var radZ = st.RotateZDeg * (MathF.PI / 180f);
                                    var cosZ = MathF.Cos(radZ);
                                    var sinZ = MathF.Sin(radZ);
                                    var offX = -bp.ViewBoxX * sx;
                                    var offY = -bp.ViewBoxY * sy;
                                    var basXform = new D2D_MATRIX_3X2_F
                                    {
                                        Anonymous = new D2D_MATRIX_3X2_F._Anonymous_e__Union
                                        {
                                            Anonymous1 = new D2D_MATRIX_3X2_F._Anonymous_e__Union._Anonymous1_e__Struct
                                            {
                                                m11 = sx * cosZ, m12 = sx * sinZ,
                                                m21 = -sy * sinZ, m22 = sy * cosZ,
                                                dx = st.X + offX * cosZ - offY * sinZ,
                                                dy = st.Y + offX * sinZ + offY * cosZ,
                                            }
                                        }
                                    };
                                    d2dRt->SetTransform(&basXform);
                                    var fillOp = Math.Clamp(st.Alpha * bp.FillAlpha, 0f, 1f);
                                    if (fillOp > 0.005f)
                                    {
                                        var fillCol = ColorFromRgb(bp.FillColorRgb, fillOp);
                                        fillBrush->SetColor(&fillCol);
                                        d2dRt->FillGeometry((ID2D1Geometry*)geom, (ID2D1Brush*)fillBrush, null);
                                    }
                                    var strokeOp = Math.Clamp(st.Alpha * bp.BorderAlpha, 0f, 1f);
                                    if (bp.BorderWidth > 0.01f && strokeOp > 0.005f)
                                    {
                                        var borderCol = ColorFromRgb(bp.BorderColorRgb, strokeOp);
                                        strokeBrush->SetColor(&borderCol);
                                        var avgScale = MathF.Max(0.001f, (MathF.Abs(sx) + MathF.Abs(sy)) * 0.5f);
                                        d2dRt->DrawGeometry((ID2D1Geometry*)geom, (ID2D1Brush*)strokeBrush, bp.BorderWidth / avgScale, null);
                                    }
                                    d2dRt->SetTransform(&identity);
                                    continue;
                                }

                                float alpha;
                                float x, y;
                                float rotZ = dm.RotateZDeg;
                                float rotY = dm.RotateYDeg;
                                float scaleMult = 1f;
                                if (dm.BasText != null)
                                {
                                    var st = dm.SampleBasState(ptsMs);
                                    alpha = st.Alpha;
                                    x = st.X;
                                    y = st.Y;
                                    rotZ = st.RotateZDeg;
                                    rotY = st.RotateYDeg;
                                    scaleMult = st.Scale;
                                }
                                else
                                {
                                    alpha = dm.CurrentOpacity(ptsMs);
                                    (x, y) = dm.CurrentPosition(ptsMs);
                                }
                                if (alpha <= 0.005f) continue;

                                var fontPx = Math.Clamp((int)Math.Round(dm.FontPx * scaleMult), 8, 240);
                                var fmt = GetOrCreateFormat(fontPx, dm.Bold, dm.FontFamily);
                                var outline = dm.HasOutline ? dm.OutlinePx : 0f;

                                var dark = new D2D1_COLOR_F { r = 0f, g = 0f, b = 0f, a = Math.Clamp(alpha * 0.92f, 0f, 1f) };
                                strokeBrush->SetColor(&dark);

                                var hasAdvancedTransform = dm.IsAdvanced &&
                                    (MathF.Abs(rotZ) > 0.01f || MathF.Abs(rotY) > 0.01f);
                                var drawX = hasAdvancedTransform ? 0f : x;
                                var drawY = hasAdvancedTransform ? 0f : y;

                                if (hasAdvancedTransform)
                                {
                                    var scaleX = MathF.Cos(rotY * (MathF.PI / 180f));
                                    if (MathF.Abs(scaleX) < 0.005f) continue;
                                    var radZ = rotZ * (MathF.PI / 180f);
                                    var cosZ = MathF.Cos(radZ);
                                    var sinZ = MathF.Sin(radZ);
                                    var advXform = new D2D_MATRIX_3X2_F
                                    {
                                        Anonymous = new D2D_MATRIX_3X2_F._Anonymous_e__Union
                                        {
                                            Anonymous1 = new D2D_MATRIX_3X2_F._Anonymous_e__Union._Anonymous1_e__Struct
                                            {
                                                m11 = scaleX * cosZ, m12 = scaleX * sinZ,
                                                m21 = -sinZ, m22 = cosZ,
                                                dx = x, dy = y,
                                            }
                                        }
                                    };
                                    d2dRt->SetTransform(&advXform);
                                }

                                var textX = drawX;
                                if (!dm.IsAdvanced && dm.IsHighLike && thumbsUpGeom != null)
                                {
                                    var iconScale = (fontPx * 0.92f) / 24f;
                                    var iconTop = drawY + fontPx * 0.08f;
                                    var xform = new D2D_MATRIX_3X2_F
                                    {
                                        Anonymous = new D2D_MATRIX_3X2_F._Anonymous_e__Union
                                        {
                                            Anonymous1 = new D2D_MATRIX_3X2_F._Anonymous_e__Union._Anonymous1_e__Struct
                                            {
                                                m11 = iconScale, m12 = 0f,
                                                m21 = 0f, m22 = iconScale,
                                                dx = drawX, dy = iconTop,
                                            }
                                        }
                                    };
                                    var gold = ColorFromRgb(DanmakuLayoutEngine.HighLikeGoldRgb, alpha);
                                    fillBrush->SetColor(&gold);
                                    d2dRt->SetTransform(&xform);
                                    d2dRt->DrawGeometry((ID2D1Geometry*)thumbsUpGeom, (ID2D1Brush*)strokeBrush, Math.Max(1.6f, outline * 2f / Math.Max(0.2f, iconScale)), null);
                                    d2dRt->FillGeometry((ID2D1Geometry*)thumbsUpGeom, (ID2D1Brush*)fillBrush, null);
                                    d2dRt->SetTransform(&identity);
                                    textX = drawX + DanmakuLayoutEngine.HighLikeIconAdvancePx(fontPx);
                                }

                                ID2D1Brush* activeFillBrush;
                                if (dm.IsVipGradual && vipBrush != null)
                                {
                                    var textSpan = Math.Max(fontPx * 2.5f, dm.WidthPx - (textX - drawX));
                                    vipBrush->SetStartPoint(new D2D_POINT_2F { x = textX, y = drawY });
                                    vipBrush->SetEndPoint(new D2D_POINT_2F { x = textX + textSpan, y = drawY });
                                    activeFillBrush = (ID2D1Brush*)vipBrush;
                                }
                                else
                                {
                                    var col = ColorFromRgb(dm.RgbColor, alpha);
                                    fillBrush->SetColor(&col);
                                    activeFillBrush = (ID2D1Brush*)fillBrush;
                                }

                                var lineCount = 1;
                                if (dm.IsAdvanced)
                                {
                                    for (var ci = 0; ci < dm.Text.Length; ci++)
                                        if (dm.Text[ci] == '\n') lineCount++;
                                }
                                var textLen = (uint)dm.Text.Length;
                                var rectRight = textX + dm.WidthPx + fontPx * 2f;
                                var rectBottom = drawY + lineCount * fontPx * 1.45f + fontPx * 0.4f;

                                fixed (char* pText = dm.Text)
                                {
                                    const D2D1_DRAW_TEXT_OPTIONS strokeOpts = D2D1_DRAW_TEXT_OPTIONS.D2D1_DRAW_TEXT_OPTIONS_NO_SNAP;
                                    const D2D1_DRAW_TEXT_OPTIONS fillOpts = D2D1_DRAW_TEXT_OPTIONS.D2D1_DRAW_TEXT_OPTIONS_ENABLE_COLOR_FONT | D2D1_DRAW_TEXT_OPTIONS.D2D1_DRAW_TEXT_OPTIONS_NO_SNAP;
                                    if (outline > 0.01f)
                                    {
                                        // 4-direction crisp outline on GPU (monochrome so color Emoji gets clean dark border)
                                        var r1 = new D2D_RECT_F { left = textX - outline, top = drawY - outline, right = rectRight - outline, bottom = rectBottom - outline };
                                        var r2 = new D2D_RECT_F { left = textX + outline, top = drawY - outline, right = rectRight + outline, bottom = rectBottom - outline };
                                        var r3 = new D2D_RECT_F { left = textX - outline, top = drawY + outline, right = rectRight - outline, bottom = rectBottom + outline };
                                        var r4 = new D2D_RECT_F { left = textX + outline, top = drawY + outline, right = rectRight + outline, bottom = rectBottom + outline };
                                        d2dRt->DrawText(pText, textLen, fmt, &r1, (ID2D1Brush*)strokeBrush, strokeOpts, DWRITE_MEASURING_MODE.DWRITE_MEASURING_MODE_NATURAL);
                                        d2dRt->DrawText(pText, textLen, fmt, &r2, (ID2D1Brush*)strokeBrush, strokeOpts, DWRITE_MEASURING_MODE.DWRITE_MEASURING_MODE_NATURAL);
                                        d2dRt->DrawText(pText, textLen, fmt, &r3, (ID2D1Brush*)strokeBrush, strokeOpts, DWRITE_MEASURING_MODE.DWRITE_MEASURING_MODE_NATURAL);
                                        d2dRt->DrawText(pText, textLen, fmt, &r4, (ID2D1Brush*)strokeBrush, strokeOpts, DWRITE_MEASURING_MODE.DWRITE_MEASURING_MODE_NATURAL);
                                    }

                                    var rMain = new D2D_RECT_F { left = textX, top = drawY, right = rectRight, bottom = rectBottom };
                                    d2dRt->DrawText(pText, textLen, fmt, &rMain, activeFillBrush, fillOpts, DWRITE_MEASURING_MODE.DWRITE_MEASURING_MODE_NATURAL);
                                }

                                if (hasAdvancedTransform)
                                {
                                    d2dRt->SetTransform(&identity);
                                }
                            }
                            CheckHr(d2dRt->EndDraw(null, null), "D2D EndDraw");
                        }

                        if (!directNv12Ready)
                        {
                            // Convert BGRA renderTex -> dedicated NV12 GPU texture completely in VRAM (zero race with async HW encoder)
                            CheckHr(d3dDevice->CreateTexture2D(&nv12TexDesc, null, &nv12Tex), "CreateNv12Tex");
                            CheckHr(videoDevice->CreateVideoProcessorOutputView((ID3D11Resource*)nv12Tex, vpEnum, &vpOutDesc, &vpOutView), "CreateVpOutView");

                            videoContext->VideoProcessorSetStreamColorSpace(videoProc, 0, &rgbColorSpace);
                            videoContext->VideoProcessorSetOutputColorSpace(videoProc, &yuvColorSpace);
                            var vpStream = new D3D11_VIDEO_PROCESSOR_STREAM
                            {
                                Enable = true,
                                OutputIndex = 0,
                                InputFrameOrField = videoFrameIdx,
                                PastFrames = 0,
                                FutureFrames = 0,
                                pInputSurface = vpInView,
                            };
                            CheckHr(videoContext->VideoProcessorBlt(videoProc, vpOutView, videoFrameIdx, 1, &vpStream), "VideoProcessorBlt");
                            videoFrameIdx++;
                        }
                        d3dContext->Flush();

                        CheckHr(PInvoke.MFCreateDXGISurfaceBuffer(tex2dIid, (Windows.Win32.System.Com.IUnknown*)nv12Tex, 0, false, &outBuf), "MFCreateDXGISurfaceBuffer");
                        uint contigLen = width * height * 3 / 2;
                        void* buf2dPtr = null;
                        if (outBuf->QueryInterface(&buf2dIid, &buf2dPtr).Succeeded && buf2dPtr != null)
                        {
                            var buf2d = (IMF2DBuffer*)buf2dPtr;
                            uint queriedLen;
                            if (buf2d->GetContiguousLength(&queriedLen).Succeeded && queriedLen > 0) contigLen = queriedLen;
                            buf2d->Release();
                        }
                        CheckHr(outBuf->SetCurrentLength(contigLen), "SetCurrentLength");

                        CheckHr(PInvoke.MFCreateSample(&outSample), "MFCreateSample");
                        CheckHr(outSample->AddBuffer(outBuf), "AddBuffer");
                        CheckHr(outSample->SetSampleTime(outTimestamp100ns), "SetSampleTime");
                        long sampleDur;
                        if (sample->GetSampleDuration(&sampleDur).Failed || sampleDur <= 0)
                            sampleDur = defaultSampleDur;
                        CheckHr(outSample->SetSampleDuration(sampleDur), "SetSampleDuration");

                        CheckHr(writer->WriteSample(outVideoStreamIdx, outSample), "WriteBurnedVideoSample");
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
                        if (firstPts100ns < 0) firstPts100ns = timestamp100ns;
                        var now = Environment.TickCount64;
                        if (now - lastProgressTick >= 100)
                        {
                            lastProgressTick = now;
                            var rel = Math.Max(0L, timestamp100ns - firstPts100ns);
                            var frac = Math.Clamp((double)rel / duration100ns, 0.0, 0.99);
                            progress(frac, true).GetAwaiter().GetResult();
                        }
                    }
                }
                finally
                {
                    Release(ref sample);
                }
            }

            CheckHr(writer->Finalize(), "SinkWriter.Finalize");
            success = File.Exists(outputMp4) && new FileInfo(outputMp4).Length > 0;
            if (!success) throw new BiliException("GPU 硬件烧录未生成有效的输出视频。");
            progress?.Invoke(1.0, true).GetAwaiter().GetResult();
        }
        finally
        {
            foreach (var entry in basGeomCache.Values)
            {
                if (entry.Geom != 0) ((ID2D1PathGeometry*)entry.Geom)->Release();
            }
            basGeomCache.Clear();
            foreach (var ptr in formatCache.Values)
            {
                if (ptr != 0) ((IDWriteTextFormat*)ptr)->Release();
            }
            formatCache.Clear();
            Release(ref dwriteFactory);
            Release(ref vpRenderOutView);
            Release(ref vpInView);
            Release(ref videoProc);
            Release(ref vpEnum);
            Release(ref videoContext);
            Release(ref videoDevice);
            Release(ref vipBrush);
            Release(ref vipStops);
            Release(ref thumbsUpGeom);
            Release(ref strokeBrush);
            Release(ref fillBrush);
            Release(ref d2dRt);
            Release(ref d2dFactory);
            Release(ref renderSurface);
            Release(ref renderTex);
            Release(ref inVideoType);
            Release(ref outVideoType);
            Release(ref writer);
            Release(ref writerAttrs);
            Release(ref nativeAudioType);
            Release(ref currentVideoType);
            Release(ref rgb32Type);
            Release(ref nativeVideoType);
            Release(ref reader);
            Release(ref readerAttrs);
            Release(ref dxgiManager);
            Release(ref multithread);
            Release(ref d3dContext);
            Release(ref d3dDevice);
            if (mfStarted) PInvoke.MFShutdown();
            if (!success)
            {
                try { File.Delete(outputMp4); } catch (IOException) { } catch (UnauthorizedAccessException) { }
            }
        }
    }

    private static D2D1_COLOR_F ColorFromRgb(int rgb, float alpha) => new()
    {
        r = ((rgb >> 16) & 0xFF) / 255f,
        g = ((rgb >> 8) & 0xFF) / 255f,
        b = (rgb & 0xFF) / 255f,
        a = alpha,
    };

    private static ID2D1PathGeometry* CreateBasPathGeometry(ID2D1Factory* factory, string svgPathData)
    {
        var segs = SvgPathParser.Parse(svgPathData);
        if (segs.Count == 0) return null;
        ID2D1PathGeometry* geom = null;
        ID2D1GeometrySink* sink = null;
        try
        {
            if (factory->CreatePathGeometry(&geom).Failed || geom == null) return null;
            if (geom->Open(&sink).Failed || sink == null) { Release(ref geom); return null; }
            sink->SetFillMode(D2D1_FILL_MODE.D2D1_FILL_MODE_WINDING);
            var figureOpen = false;
            for (var i = 0; i < segs.Count; i++)
            {
                var s = segs[i];
                switch (s.Command)
                {
                    case SvgPathParser.CmdMove:
                        if (figureOpen) sink->EndFigure(D2D1_FIGURE_END.D2D1_FIGURE_END_OPEN);
                        sink->BeginFigure(new D2D_POINT_2F { x = s.X1, y = s.Y1 }, D2D1_FIGURE_BEGIN.D2D1_FIGURE_BEGIN_FILLED);
                        figureOpen = true;
                        break;
                    case SvgPathParser.CmdLine:
                        if (!figureOpen)
                        {
                            sink->BeginFigure(new D2D_POINT_2F { x = s.X1, y = s.Y1 }, D2D1_FIGURE_BEGIN.D2D1_FIGURE_BEGIN_FILLED);
                            figureOpen = true;
                        }
                        else
                        {
                            sink->AddLine(new D2D_POINT_2F { x = s.X1, y = s.Y1 });
                        }
                        break;
                    case SvgPathParser.CmdCubic:
                        if (figureOpen)
                        {
                            var bez = new D2D1_BEZIER_SEGMENT
                            {
                                point1 = new D2D_POINT_2F { x = s.X1, y = s.Y1 },
                                point2 = new D2D_POINT_2F { x = s.X2, y = s.Y2 },
                                point3 = new D2D_POINT_2F { x = s.X3, y = s.Y3 },
                            };
                            sink->AddBezier(&bez);
                        }
                        break;
                    case SvgPathParser.CmdQuad:
                        if (figureOpen)
                        {
                            var qbez = new D2D1_QUADRATIC_BEZIER_SEGMENT
                            {
                                point1 = new D2D_POINT_2F { x = s.X1, y = s.Y1 },
                                point2 = new D2D_POINT_2F { x = s.X2, y = s.Y2 },
                            };
                            sink->AddQuadraticBezier(&qbez);
                        }
                        break;
                    case SvgPathParser.CmdClose:
                        if (figureOpen)
                        {
                            sink->EndFigure(D2D1_FIGURE_END.D2D1_FIGURE_END_CLOSED);
                            figureOpen = false;
                        }
                        break;
                }
            }
            if (figureOpen) sink->EndFigure(D2D1_FIGURE_END.D2D1_FIGURE_END_OPEN);
            if (sink->Close().Failed) { Release(ref geom); return null; }
            return geom;
        }
        catch (Exception)
        {
            Release(ref geom);
            return null;
        }
        finally
        {
            Release(ref sink);
        }
    }

    private static ID2D1PathGeometry* CreateThumbsUpGeometry(ID2D1Factory* factory)
    {
        ID2D1PathGeometry* geom = null;
        ID2D1GeometrySink* sink = null;
        try
        {
            CheckHr(factory->CreatePathGeometry(&geom), "CreateThumbsUpGeometry");
            CheckHr(geom->Open(&sink), "OpenThumbsUpSink");
            // Left cuff in 24x24 normalized box
            sink->BeginFigure(new D2D_POINT_2F { x = 2.0f, y = 11.4f }, D2D1_FIGURE_BEGIN.D2D1_FIGURE_BEGIN_FILLED);
            sink->AddLine(new D2D_POINT_2F { x = 6.4f, y = 11.4f });
            sink->AddLine(new D2D_POINT_2F { x = 6.4f, y = 21.0f });
            sink->AddLine(new D2D_POINT_2F { x = 2.0f, y = 21.0f });
            sink->EndFigure(D2D1_FIGURE_END.D2D1_FIGURE_END_CLOSED);
            // Palm + raised thumb silhouette
            sink->BeginFigure(new D2D_POINT_2F { x = 8.2f, y = 11.4f }, D2D1_FIGURE_BEGIN.D2D1_FIGURE_BEGIN_FILLED);
            sink->AddLine(new D2D_POINT_2F { x = 12.2f, y = 4.0f });
            sink->AddQuadraticBezier(new D2D1_QUADRATIC_BEZIER_SEGMENT
            {
                point1 = new D2D_POINT_2F { x = 13.2f, y = 2.2f },
                point2 = new D2D_POINT_2F { x = 14.9f, y = 3.0f },
            });
            sink->AddQuadraticBezier(new D2D1_QUADRATIC_BEZIER_SEGMENT
            {
                point1 = new D2D_POINT_2F { x = 16.1f, y = 3.8f },
                point2 = new D2D_POINT_2F { x = 15.4f, y = 6.2f },
            });
            sink->AddLine(new D2D_POINT_2F { x = 14.5f, y = 9.2f });
            sink->AddLine(new D2D_POINT_2F { x = 19.6f, y = 9.2f });
            sink->AddQuadraticBezier(new D2D1_QUADRATIC_BEZIER_SEGMENT
            {
                point1 = new D2D_POINT_2F { x = 22.1f, y = 9.2f },
                point2 = new D2D_POINT_2F { x = 21.7f, y = 11.8f },
            });
            sink->AddLine(new D2D_POINT_2F { x = 20.5f, y = 18.8f });
            sink->AddQuadraticBezier(new D2D1_QUADRATIC_BEZIER_SEGMENT
            {
                point1 = new D2D_POINT_2F { x = 20.1f, y = 21.2f },
                point2 = new D2D_POINT_2F { x = 17.6f, y = 21.2f },
            });
            sink->AddLine(new D2D_POINT_2F { x = 9.4f, y = 21.2f });
            sink->AddQuadraticBezier(new D2D1_QUADRATIC_BEZIER_SEGMENT
            {
                point1 = new D2D_POINT_2F { x = 8.2f, y = 21.2f },
                point2 = new D2D_POINT_2F { x = 8.2f, y = 19.8f },
            });
            sink->EndFigure(D2D1_FIGURE_END.D2D1_FIGURE_END_CLOSED);
            CheckHr(sink->Close(), "CloseThumbsUpSink");
            var result = geom;
            geom = null;
            return result;
        }
        finally
        {
            Release(ref sink);
            Release(ref geom);
        }
    }

    private static uint FindSelectedStreamIndex(IMFSourceReader* reader, Guid majorType)
    {
        for (uint idx = 0; idx < 16; idx++)
        {
            IMFMediaType* mt = null;
            var hr = reader->GetNativeMediaType(idx, 0, &mt);
            if (hr.Failed) break;
            try
            {
                if (mt->GetGUID(PInvoke.MF_MT_MAJOR_TYPE, out var actual).Succeeded && actual == majorType)
                    return idx;
            }
            finally
            {
                Release(ref mt);
            }
        }
        return majorType == PInvoke.MFMediaType_Video ? 0u : 1u;
    }

    private static (uint High, uint Low) GetUInt64Pair(IMFMediaType* mt, Guid key)
    {
        CheckHr(mt->GetUINT64(key, out var packed), "GetUINT64");
        return ((uint)(packed >> 32), (uint)(packed & 0xFFFFFFFFUL));
    }

    private static (uint High, uint Low) GetUInt64PairOrDefault(IMFMediaType* mt, Guid key, uint defHigh, uint defLow)
    {
        if (mt->GetUINT64(key, out var packed).Failed) return (defHigh, defLow);
        return ((uint)(packed >> 32), (uint)(packed & 0xFFFFFFFFUL));
    }

    private static ulong PackPair(uint high, uint low) => ((ulong)high << 32) | low;

    private static void CheckHr(HRESULT hr, string stage)
    {
        if (hr.Failed)
            throw new BiliException($"GPU 弹幕硬件渲染在 {stage} 阶段失败（HRESULT 0x{hr.Value:X8}）。");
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
