package io.github.bilidownload

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.bilidownload.ui.components.SaltDropdownMenu
import io.github.bilidownload.ui.components.SaltDropdownMenuItem
import io.github.bilidownload.ui.components.SaltOutlinedButton

@Composable
fun ChoiceMenu(
    label: String,
    choices: List<String>,
    selected: Int,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
    active: Boolean = true,
    selectedValue: String? = null,
    trailingText: ((Int) -> String?)? = null,
    choose: (Int) -> Unit,
) {
    val enabled = active && choices.isNotEmpty()
    var open by remember(enabled) { mutableStateOf(false) }
    val currentEnabled by rememberUpdatedState(enabled)

    Box(modifier = modifier, propagateMinConstraints = true) {
        SaltOptionDropdownButton(
            label = label,
            value = selectedValue ?: (choices.getOrNull(selected) ?: choices.firstOrNull()).orEmpty(),
            expanded = enabled && open,
            enabled = enabled,
            onClick = { if (currentEnabled) open = true },
        )
        if (enabled) {
            SaltDropdownMenu(expanded = open, onDismissRequest = { open = false }, alignEnd = alignEnd) {
                choices.forEachIndexed { index, name ->
                    SaltDropdownMenuItem(
                        text = name,
                        trailingText = trailingText?.invoke(index),
                        selected = index == selected,
                        onClick = {
                            open = false
                            if (currentEnabled) choose(index)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SaltOptionDropdownButton(
    label: String,
    value: String,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val salt = saltColors()
    val typography = MaterialTheme.typography
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 270f else 90f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f),
        label = "choiceArrow",
    )
    val borderColor by animateColorAsState(
        targetValue = if (expanded) colors.primary.copy(alpha = 0.55f) else salt.subtleBorder,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "choiceBorder",
    )
    val arrowTint by animateColorAsState(
        targetValue = if (expanded) colors.primary else colors.onSurfaceVariant,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "choiceArrowTint",
    )
    SaltOutlinedButton(
        onClick = onClick,
        modifier = modifier.width(IntrinsicSize.Max).heightIn(min = 38.dp),
        enabled = enabled,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = salt.subCard, disabledContainerColor = salt.subCard),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = typography.labelLarge,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (value.isNotEmpty()) {
                AnimatedContent(
                    targetState = value,
                    modifier = Modifier.weight(1f, fill = false),
                    transitionSpec = {
                        (fadeIn(tween(170, easing = FastOutSlowInEasing)) +
                            slideInVertically(tween(170, easing = FastOutSlowInEasing)) { it / 3 })
                            .togetherWith(
                                fadeOut(tween(110, easing = FastOutSlowInEasing)) +
                                    slideOutVertically(tween(110, easing = FastOutSlowInEasing)) { -it / 3 },
                            )
                            .using(SizeTransform(clip = false))
                    },
                    label = "choiceValueText",
                ) { shown ->
                    Text(
                        text = shown,
                        style = typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.width(4.dp))
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(14.dp).rotate(arrowRotation),
            tint = arrowTint,
        )
    }
}
