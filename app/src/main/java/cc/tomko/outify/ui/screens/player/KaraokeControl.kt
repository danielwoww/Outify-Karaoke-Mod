package cc.tomko.outify.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cc.tomko.outify.R
import cc.tomko.outify.karaoke.KaraokeState
import cc.tomko.outify.karaoke.KaraokeStatus
import kotlin.math.roundToInt

/**
 * Turns karaoke on and off, and sets how much of the vocals it takes out: all of them at 100%. The button above it takes
 * out the backing vocals too. [preparing]: nothing can be heard yet.
 *
 * [playsElsewhere]: this phone only controls another device, so it has no music to take vocals out of. Then the button lets
 * the user choose this phone instead.
 */
@Composable
fun KaraokeControl(
    state: KaraokeState,
    playsElsewhere: Boolean,
    preparing: Boolean,
    onChooseDevice: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onStrengthChange: (Float) -> Unit,
    onKeepBackingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val on = state.status == KaraokeStatus.ON && !playsElsewhere
    val starting = state.status == KaraokeStatus.STARTING && !playsElsewhere
    val busy = starting || (on && preparing)
    val strengthLabel = stringResource(R.string.karaoke_strength)

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AnimatedVisibility(on && state.canRemoveBacking) {
            FilterChip(
                selected = !state.keepBacking,
                onClick = { onKeepBackingChange(!state.keepBacking) },
                label = { Text(stringResource(R.string.karaoke_remove_backing)) },
                leadingIcon = {
                    Icon(if (state.keepBacking) Icons.Filled.Groups else Icons.Filled.Check, contentDescription = null, Modifier.size(18.dp))
                },
                shape = RoundedCornerShape(50),
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary,
                ),
                border = null,
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(6.dp),
            ) {
                Surface(
                    checked = on || starting,
                    onCheckedChange = { if (playsElsewhere) onChooseDevice() else onEnabledChange(it) },
                    shape = RoundedCornerShape(50),
                    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(Icons.Filled.Mic, contentDescription = null, Modifier.size(18.dp))
                        }
                        Text(stringResource(R.string.karaoke), style = MaterialTheme.typography.labelLarge)
                    }
                }

                val problem = if (playsElsewhere) R.string.karaoke_plays_elsewhere else when (state.status) {
                    KaraokeStatus.NOT_AVAILABLE -> R.string.karaoke_not_available
                    KaraokeStatus.TOO_SLOW -> R.string.karaoke_too_slow
                    else -> null
                }
                if (problem != null) {
                    Text(
                        stringResource(problem),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f, fill = false).padding(end = 10.dp),
                    )
                }
                AnimatedVisibility(on, Modifier.weight(1f, fill = false)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Slider(
                            value = state.strength,
                            onValueChange = onStrengthChange,
                            modifier = Modifier.weight(1f).semantics { contentDescription = strengthLabel },
                        )
                        Text(
                            stringResource(R.string.karaoke_percent, (state.strength * 100).roundToInt()),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.widthIn(min = 52.dp).padding(start = 8.dp, end = 6.dp),
                        )
                    }
                }
            }
        }
    }
}
