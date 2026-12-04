package com.bettercallsoul

import android.app.Activity
import android.app.Dialog
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bettercallsoul.ui.BcsTheme
import com.bettercallsoul.ui.MeetYellow
import com.bettercallsoul.ui.WhatsAppGreen
import com.bettercallsoul.whatsapp.CallApp

/**
 * Which app to call with: a green WhatsApp button and a yellow Meet one, under who is being called and
 * whether it is voice or video. Picking one is the yes; a tap beside or Cancel calls nobody. Drawn over
 * whatever screen asked, the app's own or a widget's.
 */
internal object CallChooser {
    fun show(
        activity: Activity,
        who: String,
        video: Boolean,
        apps: List<CallApp>,
        onPick: (CallApp) -> Unit,
        onShown: (Boolean) -> Unit,
    ) {
        val dialog = Dialog(activity)
        val view = ComposeView(activity).apply {
            (activity as? LifecycleOwner)?.let(::setViewTreeLifecycleOwner)
            (activity as? SavedStateRegistryOwner)?.let(::setViewTreeSavedStateRegistryOwner)
            setContent {
                BcsTheme {
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(28.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            stringResource(if (video) R.string.video_call else R.string.voice_call_internet),
                            fontSize = 20.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            who,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(20.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                            apps.forEach { app ->
                                Choice(app, video) {
                                    dialog.dismiss()
                                    onPick(app)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = { dialog.dismiss() }) { Text(stringResource(R.string.action_cancel)) }
                    }
                }
            }
        }
        dialog.setContentView(view)
        // A tap beside the box closes it, as Cancel does.
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
        dialog.setOnDismissListener { onShown(false) }
        onShown(true)
        dialog.show()
    }

    @androidx.compose.runtime.Composable
    private fun Choice(app: CallApp, video: Boolean, onClick: () -> Unit) {
        val (color, name) = when (app) {
            CallApp.WhatsApp -> WhatsAppGreen to R.string.whatsapp
            CallApp.Meet -> MeetYellow to R.string.meet
        }
        Column(
            Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            androidx.compose.foundation.layout.Box(
                Modifier.size(64.dp).clip(CircleShape).background(color),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (video) Icons.Filled.Videocam else Icons.Filled.Call, contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text(stringResource(name), fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
