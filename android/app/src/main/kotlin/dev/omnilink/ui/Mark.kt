package dev.omnilink.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.omnilink.R

/** The OmniLink mark ("wire walker"), in mint. Decorative: it always sits next to the name. Size it with [modifier]. */
@Composable
fun Mark(modifier: Modifier = Modifier) {
    Image(
        painterResource(R.drawable.ic_mark),
        contentDescription = null,
        modifier = modifier.size(width = 48.dp, height = 37.dp),
        colorFilter = ColorFilter.tint(Mint),
    )
}

private val ascii = listOf(
    """           /`.""",
    """      .--~'   `.""",
    """    .'      (o) `.""",
    """   /             _>""",
    """  |   ._____.--''""",
    """ (@)-' /|     |\""",
    """o======''=====''======o""",
).joinToString("\n")

/** The mark as ASCII art, for terminal-styled places such as the first-run banner. */
@Composable
fun AsciiMark(modifier: Modifier = Modifier) {
    Text(
        ascii,
        modifier.clearAndSetSemantics {},
        color = Mint,
        style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 15.sp),
        softWrap = false,
    )
}
