package com.bettercallsoul.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** On a tablet or an unfolded phone the screens keep a phone's width, in the middle. */
val MaxContentWidth = 600.dp

/** Fills its parent, with [content] no wider than [MaxContentWidth] and centred. */
@Composable
fun PhoneWidth(content: @Composable BoxScope.() -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = MaxContentWidth).fillMaxSize(), content = content)
    }
}
