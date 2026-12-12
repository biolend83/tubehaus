package app.tubehaus.ui

import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.border
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

@Composable
internal fun Group(t: String) {
    if (LocalPlatform.current.tv) Text(t, style = MaterialTheme.typography.titleSmall, color = Blue, modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp))
    else SectionLabel(t)
}

/** a setting's name in bold and what it does in grey under it (the web's .sx-tx) */
@Composable
private fun Words(title: String, sub: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
internal fun SItem(title: String, sub: String, onClick: () -> Unit) {
    // a row that opens something: the arrow at the end says so
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Words(title, sub, Modifier.weight(1f))
        if (!LocalPlatform.current.tv) Icon(Sym.ChevronRight.outline, null, Modifier.padding(start = 8.dp).size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Toggle(title: String, sub: String, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    val tv = LocalPlatform.current.tv
    // turned: the row washes over in the accent for a moment, with a tick under the finger, so the change is felt
    val wash = remember { androidx.compose.animation.core.Animatable(0f) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val tint = accent
    Row(Modifier.fillMaxWidth().heightIn(min = if (tv) 0.dp else 60.dp)
        .drawBehind { if (wash.value > 0.01f) drawRect(tint.copy(alpha = 0.14f * wash.value)) }
        .toggleable(on, enabled = enabled, role = Role.Switch) {
            if (!tv) {
                haptic.performHapticFeedback(if (it) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff)
                scope.launch { wash.snapTo(1f); wash.animateTo(0f, androidx.compose.animation.core.tween(700, easing = Motion.out)) }
            }
            set(it)
        }
        .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Words(title, sub, Modifier.weight(1f).padding(end = 12.dp))
        // a TV: an "off" switch has to read as a switch on dark and black themes (it nearly vanished);
        // elsewhere the web's switch, teal when on, a white knob on a grey track when off
        Switch(on, null, enabled = enabled, colors = if (tv) SwitchDefaults.colors(
            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
            uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
        ) else SwitchDefaults.colors(
            checkedThumbColor = Color.White, checkedTrackColor = accent, checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White, uncheckedTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
            uncheckedBorderColor = Color.Transparent,
        ), thumbContent = if (tv) null else ({
            // a tick in the knob when on: on or off reads at a glance, not only by colour
            androidx.compose.animation.AnimatedVisibility(on, enter = androidx.compose.animation.scaleIn(androidx.compose.animation.core.spring(0.5f, 500f)),
                exit = androidx.compose.animation.scaleOut()) {
                Icon(Sym.Check.outline, null, Modifier.size(14.dp), tint = accent)
            }
        }))
    }
}

@Composable
internal fun Choice(title: String, value: String, options: List<Pair<String, String>>, pick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val menu: @Composable () -> Unit = {
        DropdownMenu(open, { open = false }) {
            for ((k, label) in options) DropdownMenuItem(text = { Text(label) }, onClick = { open = false; pick(k) })
        }
    }
    if (LocalPlatform.current.tv) {
        Box { SItem(title, value) { open = true }; menu() }
        return
    }
    // the web's .sx-sel: the name on the left, the value in a box on the right with a small arrow
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val phone = LocalCompact.current || maxWidth < 560.dp
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable { open = true }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Box {
            val box = Round(12.dp)
            Row(
                Modifier.height(40.dp).widthIn(min = if (phone) 0.dp else 180.dp, max = if (phone) 170.dp else 260.dp).clip(box)
                    .background(c.surfaceContainerHigh).border(1.dp, c.outline, box).padding(start = 14.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = !phone))
                Icon(Sym.KeyboardArrowDown.outline, null, Modifier.padding(start = 6.dp).size(18.dp), tint = c.onSurfaceVariant)
            }
            menu()
        }
    }
    }
}

/**
 * A choice of a few, as the web's .sx-seg: the options side by side in a grey groove, the chosen
 * one raised. A phone stacks it under the name, each option sharing the width. A TV: [Choice].
 */
@Composable
internal fun Seg(title: String, sel: String, options: List<Pair<String, String>>, pick: (String) -> Unit) {
    if (LocalPlatform.current.tv) { Choice(title, options.firstOrNull { it.first == sel }?.second ?: options[0].second, options, pick); return }
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < 0.5f
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    // stacked under the name when there is little room (a phone, a narrow window)
    val phone = LocalCompact.current || maxWidth < 560.dp
    val groove: @Composable (Modifier) -> Unit = { m ->
        Row(m.height(IntrinsicSize.Min).clip(Round(14.dp)).background(c.onSurface.copy(alpha = 0.07f)).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for ((k, label) in options) {
                val on = k == sel
                val seg = Round(10.dp)
                val bg by animateColorAsState(if (!on) Color.Transparent else if (dark) Color.White.copy(alpha = 0.13f) else c.surfaceContainerHigh, tween(Motion.SHORT))
                Box(
                    (if (phone) Modifier.weight(1f) else Modifier).fillMaxHeight().heightIn(min = 34.dp)
                        .then(if (on && !dark) Modifier.shadow(2.dp, seg) else Modifier)
                        .tvClickable(seg, sink = 0.96f) { pick(k) }.clip(seg).background(bg)
                        .padding(horizontal = if (phone) 4.dp else 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, fontSize = if (phone) 12.sp else 13.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (on) c.onSurface else c.onSurfaceVariant)
                }
            }
        }
    }
    if (phone) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        groove(Modifier.padding(top = 10.dp).fillMaxWidth())
    } else Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).padding(end = 12.dp))
        groove(Modifier)
    }
    }
}

/** a grey explanation under a setting */
@Composable
internal fun Note(text: String) {
    if (LocalPlatform.current.tv) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        return
    }
    // the web's .sx-note: a lighter box inside the card
    Text(text, fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp).clip(Round(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 12.dp))
}
