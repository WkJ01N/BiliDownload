package io.github.bilidownload

import kotlin.random.Random

internal object PageFooters {
    const val HOME_CHEERS_TEXT = "哔哩哔哩(  °-  °)つロ干杯~"
    const val CLICKABLE_HINT_TIP = "这里是可以点的哟"
    const val CLICKABLE_TIP_CLICKS_PREF_KEY = "queue_clickable_tip_clicks"

    val queueTips: List<String> = listOf(
        "右下角快捷按钮支持三连点，粘贴解析下载一气呵成",
        "解析较慢时点第三下快捷按钮，解析完成后会自动下载",
        "解析中点「取消解析」可随时中止当前请求",
        "多条链接换行输入，可一次批量解析",
        "解析进行时切到其他页面或后台，任务不会中断",
        "删除的已完成记录默认进入设置中的回收站，随时可恢复",
        "本地已删除的文件在已完成页可直接一键重新下载",
        "长按回到顶部按钮可快速定位列表位置",
        "可在设置中自由调整快捷按钮显示与位置",
        "解析 B 站视频时可勾选附带弹幕哦",
        "可在已完成页点击「合成弹幕」来补上弹幕",
        "弹幕可以在设置中预览并调整参数，高赞弹幕有大拇指哦",
        "设置里点击滑条右侧的数值，可以输入精确数值",
        "支持在「外观与交互」里自定义任意主题强调色或开启震动反馈",
        "在「性能与视觉」中可一键切换性能预设",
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
        CLICKABLE_HINT_TIP,
    )

    val clickableHintTipIndex: Int get() = queueTips.lastIndex

    fun isClickableHintTip(index: Int): Boolean = index == clickableHintTipIndex

    fun queueTipWeight(index: Int, clickableHintClicks: Int): Double {
        if (index != clickableHintTipIndex) return 1.0
        val clicks = clickableHintClicks.coerceAtLeast(0)
        return if (clicks == 0) 1.0 else (1.0 / (1.0 + clicks * 4.0)).coerceAtLeast(0.10)
    }

    fun pickInitialQueueTipIndex(clickableHintClicks: Int, random: Random = Random.Default): Int =
        pickWeightedQueueTipIndex(excludeIndex = -1, clickableHintClicks = clickableHintClicks, random = random)

    fun nextQueueTipIndex(current: Int, clickableHintClicks: Int, random: Random = Random.Default): Int =
        pickWeightedQueueTipIndex(
            excludeIndex = current.coerceIn(0, queueTips.lastIndex),
            clickableHintClicks = clickableHintClicks,
            random = random,
        )

    private fun pickWeightedQueueTipIndex(excludeIndex: Int, clickableHintClicks: Int, random: Random): Int {
        val size = queueTips.size
        if (size <= 1) return 0
        var totalWeight = 0.0
        for (i in 0 until size) {
            if (i == excludeIndex) continue
            totalWeight += queueTipWeight(i, clickableHintClicks)
        }
        val target = random.nextDouble() * totalWeight
        var acc = 0.0
        var lastCandidate = 0
        for (i in 0 until size) {
            if (i == excludeIndex) continue
            lastCandidate = i
            acc += queueTipWeight(i, clickableHintClicks)
            if (target < acc) return i
        }
        return lastCandidate
    }

    val queueKaomojis: List<String> = listOf(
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
    )

    val completedKaomojis: List<String> = queueKaomojis

    fun nextDistinctIndex(current: Int, size: Int, random: Random = Random.Default): Int {
        if (size <= 1) return 0
        val offset = 1 + random.nextInt(size - 1)
        return (current.coerceIn(0, size - 1) + offset) % size
    }

    fun completedCompanionLabel(count: Int): String = "已帮你保存 $count 个文件"
}
