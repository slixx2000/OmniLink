package dev.omnilink.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.omnilink.R
import dev.omnilink.net.LinkState

/** A screen: top bar (menu or back) and title over scrolling content. */
@Composable
fun Page(
    title: String,
    nav: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        TopBar(title, nav)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable
fun TopBar(title: String, nav: @Composable () -> Unit) = TopBar(title, nav) {}

/** A top bar with [actions] at its end. */
@Composable
fun TopBar(title: String, nav: @Composable () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        nav()
        Text(
            title,
            Modifier.weight(1f).padding(start = 4.dp, end = 16.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "Back" }) {
        Icon(painterResource(R.drawable.ic_back), contentDescription = null, tint = Mint)
    }
}

/** Three mint bars; opens the navigation drawer. */
@Composable
fun MenuButton(onOpen: () -> Unit) {
    IconButton(onClick = onOpen, modifier = Modifier.semantics { contentDescription = "Open menu" }) {
        Icon(painterResource(R.drawable.ic_menu), contentDescription = null, tint = Mint)
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    // No border: the lighter surface sets it apart, and an outline is left to mean "a button".
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = Panel,
        content = content,
    )
}

@Composable
fun SectionLabel(text: String) {
    Text("# $text", Modifier.padding(top = 8.dp).semantics { heading() }, color = Mint, style = MaterialTheme.typography.labelMedium)
}

/** A plugin's icon on a cream-tinted tile. Decorative: the name is always next to it. */
@Composable
fun PluginIcon(@DrawableRes icon: Int, small: Boolean = false) {
    Box(
        Modifier.size(if (small) 32.dp else 40.dp).background(CreamTint, MaterialTheme.shapes.small),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), contentDescription = null, Modifier.size(if (small) 18.dp else 22.dp), tint = Cream) }
}

/** A row that opens something: title, one dim line, chevron. */
@Composable
fun NavRow(title: String, detail: String, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, color = Dim, style = MaterialTheme.typography.bodySmall)
        }
        Chevron()
    }
}

@Composable
fun Chevron() = Text("›", Modifier.clearAndSetSemantics {}, color = Dim, style = MaterialTheme.typography.headlineSmall)

@Composable
fun ToggleRow(title: String, explanation: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, role = Role.Switch, onValueChange = onChange).heightIn(min = 56.dp).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            explanation?.let { Text(it, color = Dim, style = MaterialTheme.typography.bodySmall) }
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

/** One card, one row per item, separated by hairlines. */
@Composable
fun <T> Rows(items: List<T>, row: @Composable (T) -> Unit) {
    Card {
        Column {
            items.forEachIndexed { i, item ->
                if (i > 0) HorizontalDivider(color = Line)
                row(item)
            }
        }
    }
}

@Composable
fun Field(name: String, value: String) {
    Row {
        Text(name.padEnd(9), color = Dim, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** "● connected · 31 ms": the dot and word in the state's colour, the detail dimmed. */
@Composable
fun StateLine(state: LinkState?, brief: Boolean) {
    val (word, color, detail) = when (state) {
        is LinkState.Connected -> Triple("connected", Mint, "${state.roundTripMs} ms")
        is LinkState.Connecting -> Triple("connecting…", Amber, null)
        is LinkState.Disconnected -> Triple("disconnected", Coral, state.reason.takeUnless { brief })
        is LinkState.Unpaired -> Triple("unpaired by the computer", Coral, null)
        null -> Triple("not connected", Dim, null)
    }
    Dot(word, color, detail)
}

@Composable
fun Dot(word: String, color: Color, detail: String? = null) {
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = color)) { append("● $word") }
            if (detail != null) withStyle(SpanStyle(color = Dim)) { append(" · $detail") }
        },
        style = MaterialTheme.typography.labelMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The progress or problem line, pinned under every screen. */
@Composable
fun StatusLine(text: String) {
    Column {
        HorizontalDivider(color = Line)
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = Mint)) { append("> ") }
                append(text)
            },
            Modifier.fillMaxWidth().background(Panel).padding(horizontal = 20.dp, vertical = 12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelMedium,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The concept's terminal window: three dots, then [content]. */
@Composable
fun TerminalCard(content: @Composable ColumnScope.() -> Unit) {
    Card {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(Coral, Amber, Mint).forEach { Box(Modifier.size(10.dp).background(it, androidx.compose.foundation.shape.CircleShape)) }
            }
            content()
        }
    }
}

@Composable
fun Prompt() = Text("> " + cursor(), color = Mint, style = MaterialTheme.typography.titleSmall)

/** "searching..." that visibly works: one to three dots, the width kept so nothing next to it moves. */
@Composable
fun dots(): String {
    val step by rememberInfiniteTransition(label = "dots")
        .animateFloat(0f, 4f, infiniteRepeatable(tween(1_600, easing = LinearEasing)), label = "step")
    return ".".repeat(step.toInt().coerceIn(0, 3)).padEnd(3)
}

/** The heading over a plugin's explanation: a question mark, read out as "How it works". */
@Composable
fun HelpLabel() {
    Icon(
        painterResource(R.drawable.ic_help), contentDescription = "How it works",
        Modifier.padding(top = 8.dp).size(20.dp).semantics { heading() }, tint = Mint,
    )
}

/** A blinking terminal cursor. */
@Composable
fun cursor(): String {
    val phase by rememberInfiniteTransition(label = "cursor")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1_100, easing = LinearEasing)), label = "blink")
    return if (phase < 0.55f) "_" else " "
}
