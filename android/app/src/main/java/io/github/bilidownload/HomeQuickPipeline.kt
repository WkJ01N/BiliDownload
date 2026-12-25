package io.github.bilidownload

internal enum class HomeQuickPendingIntent {
    None,
    AutoParse,
    AutoDownload,
}

internal enum class HomeSecondaryFabMode {
    None,
    CancelQueuedDownload,
    CloseResults,
}

internal enum class HomeQuickTapDecision {
    StartPaste,
    BufferAutoParse,
    StartParse,
    ArmAutoDownload,
    StartDownload,
    AlreadyArmedFeedback,
}

internal data class HomeQuickTapContext(
    val inputBlank: Boolean,
    val pasting: Boolean,
    val preparingParse: Boolean,
    val parsing: Boolean,
    val estimating: Boolean,
    val canDownload: Boolean,
    val inputMatchesParsed: Boolean,
    val pendingIntent: HomeQuickPendingIntent,
)

internal object HomeQuickPipeline {
    const val VISUAL_BUSY_GRACE_MS = 140L
    const val BUFFERED_SECONDARY_GRACE_MS = 100L

    fun decideTap(ctx: HomeQuickTapContext): HomeQuickTapDecision = when {
        ctx.pasting -> when (ctx.pendingIntent) {
            HomeQuickPendingIntent.AutoDownload -> HomeQuickTapDecision.AlreadyArmedFeedback
            HomeQuickPendingIntent.AutoParse -> HomeQuickTapDecision.ArmAutoDownload
            HomeQuickPendingIntent.None -> HomeQuickTapDecision.BufferAutoParse
        }
        ctx.preparingParse || ctx.parsing || (ctx.estimating && ctx.inputMatchesParsed) -> when (ctx.pendingIntent) {
            HomeQuickPendingIntent.AutoDownload -> HomeQuickTapDecision.AlreadyArmedFeedback
            else -> HomeQuickTapDecision.ArmAutoDownload
        }
        ctx.inputBlank -> HomeQuickTapDecision.StartPaste
        ctx.canDownload && ctx.inputMatchesParsed -> HomeQuickTapDecision.StartDownload
        else -> HomeQuickTapDecision.StartParse
    }

    fun resolveSecondaryFabMode(
        autoDownloadArmed: Boolean,
        showAutoDownloadCancelVisual: Boolean,
        showQuickClose: Boolean,
        isBusy: Boolean,
    ): HomeSecondaryFabMode = when {
        autoDownloadArmed && showAutoDownloadCancelVisual -> HomeSecondaryFabMode.CancelQueuedDownload
        showQuickClose && !isBusy && !autoDownloadArmed -> HomeSecondaryFabMode.CloseResults
        else -> HomeSecondaryFabMode.None
    }

    fun shouldTriggerAutoDownload(
        autoDownloadArmed: Boolean,
        armedKey: String?,
        activeParsedKey: String?,
        loading: Boolean,
        sizeLoading: Boolean,
        canDownload: Boolean,
        searchMode: Boolean,
    ): Boolean = !searchMode &&
        autoDownloadArmed &&
        !loading &&
        !sizeLoading &&
        canDownload &&
        activeParsedKey != null &&
        (armedKey == null || armedKey == activeParsedKey)

    fun shouldShowCancelQueuedImmediately(showParsingVisual: Boolean): Boolean = showParsingVisual
}
