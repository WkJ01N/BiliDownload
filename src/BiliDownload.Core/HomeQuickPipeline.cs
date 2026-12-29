namespace BiliDownload.Core;

public enum HomeQuickPendingIntent
{
    None,
    AutoParse,
    AutoDownload,
}

public enum HomeSecondaryFabMode
{
    None,
    CancelQueuedDownload,
    CloseResults,
}

public enum HomeQuickTapDecision
{
    StartPaste,
    BufferAutoParse,
    StartParse,
    ArmAutoDownload,
    StartDownload,
    AlreadyArmedFeedback,
}

public readonly record struct HomeQuickTapContext(
    bool InputBlank,
    bool Pasting,
    bool PreparingParse,
    bool Parsing,
    bool Estimating,
    bool CanDownload,
    bool InputMatchesParsed,
    HomeQuickPendingIntent PendingIntent);

public static class HomeQuickPipeline
{
    public const int VisualBusyGraceMs = 140;
    public const int BufferedSecondaryGraceMs = 100;

    public static HomeQuickTapDecision DecideTap(HomeQuickTapContext ctx)
    {
        if (ctx.Pasting)
        {
            return ctx.PendingIntent switch
            {
                HomeQuickPendingIntent.AutoDownload => HomeQuickTapDecision.AlreadyArmedFeedback,
                HomeQuickPendingIntent.AutoParse => HomeQuickTapDecision.ArmAutoDownload,
                _ => HomeQuickTapDecision.BufferAutoParse,
            };
        }

        if (ctx.PreparingParse || ctx.Parsing || (ctx.Estimating && ctx.InputMatchesParsed))
        {
            return ctx.PendingIntent == HomeQuickPendingIntent.AutoDownload
                ? HomeQuickTapDecision.AlreadyArmedFeedback
                : HomeQuickTapDecision.ArmAutoDownload;
        }

        if (ctx.InputBlank) return HomeQuickTapDecision.StartPaste;
        if (ctx.CanDownload && ctx.InputMatchesParsed) return HomeQuickTapDecision.StartDownload;
        return HomeQuickTapDecision.StartParse;
    }

    public static HomeSecondaryFabMode ResolveSecondaryFabMode(
        bool autoDownloadArmed,
        bool showAutoDownloadCancelVisual,
        bool showQuickClose,
        bool isBusy)
    {
        if (autoDownloadArmed && showAutoDownloadCancelVisual) return HomeSecondaryFabMode.CancelQueuedDownload;
        if (showQuickClose && !isBusy && !autoDownloadArmed) return HomeSecondaryFabMode.CloseResults;
        return HomeSecondaryFabMode.None;
    }

    public static bool ShouldTriggerAutoDownload(
        bool autoDownloadArmed,
        string? armedKey,
        string? activeParsedKey,
        bool loading,
        bool estimating,
        bool canDownload,
        bool searchMode) =>
        !searchMode &&
        autoDownloadArmed &&
        !loading &&
        !estimating &&
        canDownload &&
        activeParsedKey != null &&
        (armedKey == null || armedKey == activeParsedKey);

    public static bool ShouldShowCancelQueuedImmediately(bool showParsingVisual) => showParsingVisual;
}

public static class PageFooters
{
    public const string HomeCheersText = "哔哩哔哩(  °-  °)つロ干杯~";

    public const string ClickableHintTip = "这里是可以点的哟";

    public static IReadOnlyList<string> QueueTips { get; } =
    [
        "右下角快捷按钮支持三连点，粘贴解析下载一气呵成",
        "解析较慢时点第三下快捷按钮，解析完成后会自动下载",
        "解析中点「取消解析」可随时中止当前请求",
        "多条链接换行输入，可一次批量解析",
        "解析进行时切到其他页面，任务也会在后台继续",
        "删除的已完成记录默认进入设置中的回收站，随时可恢复",
        "本地已删除的文件在已完成页可直接一键重新下载",
        "长按回到顶部按钮可快速定位列表位置",
        "可在设置中自由开关快捷按钮",
        "解析 B 站视频时可勾选附带弹幕哦",
        "可在已完成页点击「合成弹幕」来补上弹幕",
        "弹幕可以在设置中预览并调整参数，高赞弹幕有大拇指哦",
        "设置里点击滑条右侧的数值，可以输入精确数值",
        "支持在「外观与交互」里自定义任意主题强调色",
        "在「外观与交互」中可一键切换性能预设",
        "单任务支持多线程分片加速，慢速线路会自动切换备用节点",
        "已完成页与回收站均支持按文件大小排序，长按卡片即可多选管理",
        "单独勾选「原视频 BV 号」，基本不会增加视频体积",
        "删除任务时支持保留记录，以后还能一键重下",
        "解析页会自动提取链接，不用手动删多余文字",
        "首页可以切到「网易云搜索」，直接搜歌名、歌手、专辑或歌单下载",
        "下载前点条目上的「改名」就能单独重命名文件",
        "X 的动图条目支持自由切换下载原始 MP4 或转成 GIF",
        "首页「工具箱」支持本地音频格式转换与加密音频解密",
        "设置里可以将「快速定位」样式切换为很酷的准焦螺旋",
        "列表觉得太挤或太宽，可以在外观设置里切换紧凑、标准、舒适三种密度",
        "设置里支持导出和导入便携备份，换设备或重装时配置不会丢",
        "支持批量导入文本里的链接，大批量链接会自动分批解析避免卡顿",
        "设置里可以自由调整同时下载数、单任务线程数和限速上限",
        "网络不稳定时可在设置中配置自定义代理，网易云支持自定义 X-Real-IP",
        ClickableHintTip,
    ];

    public static int ClickableHintTipIndex => QueueTips.Count - 1;

    public static bool IsClickableHintTip(int index) => index == ClickableHintTipIndex;

    public static double QueueTipWeight(int index, int clickableHintClicks)
    {
        if (index != ClickableHintTipIndex) return 1.0;
        var clicks = Math.Max(0, clickableHintClicks);
        return clicks == 0 ? 1.0 : Math.Max(0.10, 1.0 / (1.0 + clicks * 4.0));
    }

    public static int PickInitialQueueTipIndex(int clickableHintClicks, Random? random = null) =>
        PickWeightedQueueTipIndex(excludeIndex: -1, clickableHintClicks, random);

    public static int NextQueueTipIndex(int current, int clickableHintClicks, Random? random = null) =>
        PickWeightedQueueTipIndex(excludeIndex: Math.Clamp(current, 0, QueueTips.Count - 1), clickableHintClicks, random);

    private static int PickWeightedQueueTipIndex(int excludeIndex, int clickableHintClicks, Random? random)
    {
        var count = QueueTips.Count;
        if (count <= 1) return 0;
        var totalWeight = 0.0;
        for (var i = 0; i < count; i++)
        {
            if (i == excludeIndex) continue;
            totalWeight += QueueTipWeight(i, clickableHintClicks);
        }
        var target = (random ?? Random.Shared).NextDouble() * totalWeight;
        var acc = 0.0;
        var lastCandidate = 0;
        for (var i = 0; i < count; i++)
        {
            if (i == excludeIndex) continue;
            lastCandidate = i;
            acc += QueueTipWeight(i, clickableHintClicks);
            if (target < acc) return i;
        }
        return lastCandidate;
    }

    public static IReadOnlyList<string> QueueKaomojis { get; } =
    [
        "(*´ω`*)",
        "(*´∇`*)",
        "(*^ω^*)",
        "(❁´ω`❁)",
        "❀(*´▽`*)❀",
        "(⌒-⌒)",
        "(o^∇^o)",
        "((´∀`*))",
        "\\(*´ω`*)/",
        "＼(^o^)／",
        "(☆‿☆)",
        "(/ω＼✿)",
        "(╯✧▽✧)╯",
        "(≧◡≦)",
        "(≧◡≦)♡",
        "(*'▽'*)",
        "(っ'ヮ'c)",
        "(∪^ω^)",
        "(*'∀')b☆",
        "(≧▽≦)b",
        "(^_-)-☆",
        "v(≧∇≦)v",
        "(◕‿◕)",
        "∩( ˘ω˘ )∩",
        "♪(´▽`)ノ",
        "♪(*´∀`*)♪",
        "♪(o´▽`o)ノ",
        "♪(っ*´∀`)ノ",
        "(♥ω♥*)",
        "(っ*'ω'*c)",
        "(*˘◡˘*)♡",
        "(＾▽＾)ノ",
        "( ´ω` )",
        "(*´˘`*)",
        "( ˆωˆ )",
        "(´∀`*)",
        "(＾ω＾)",
        "(✿◠‿◠)",
        "( ´ ▽ ` )b",
        "(⊙ω⊙)b",
        "(*^^*)",
        "( ＾∀＾)",
        "(´-ω-`)",
        "ヾ(≧▽≦*)o",
        "(￣▽￣)／",
        "(*^▽^*)",
        "(๑˃̵ᴗ˂̵)",
        "(๑´ω`๑)♡",
        "(◍´꒳`◍)",
        "(˶ᵔ ᵕ ᵔ˶)",
        "(*ˊᵕˋ*)",
        "( ◜◡◝ )",
        "(*╹▽╹*)",
        "(๑•ᴗ•๑)",
        "(●´ω｀●)",
        "(ˊ˘ˋ* )♡",
        "(*ˊᗜˋ*)♡",
        "( ˘ᵕ˘ )",
        "( ˙︶˙ )",
        "(´▽`)",
    ];

    public static IReadOnlyList<string> CompletedKaomojis => QueueKaomojis;

    public static int NextDistinctIndex(int current, int count, Random? random = null)
    {
        if (count <= 1) return 0;
        var clamped = Math.Clamp(current, 0, count - 1);
        var offset = 1 + (random ?? Random.Shared).Next(count - 1);
        return (clamped + offset) % count;
    }

    public static string CompletedCompanionLabel(int count) => $"已帮你保存 {count} 个文件";
}
