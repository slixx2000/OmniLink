package dev.omnilink.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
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
