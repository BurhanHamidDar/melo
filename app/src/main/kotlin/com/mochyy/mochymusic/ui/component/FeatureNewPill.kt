// FeatureNewPill.kt

package com.mochyy.mochymusic.ui.component

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.mochyy.mochymusic.LocalDownloadUtil
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.playback.DeviceSaveState
import com.mochyy.mochymusic.playback.DeviceSaveTrack
import kotlinx.coroutines.flow.flowOf

private val FeaturedPillAccent = Color(0xFF86EF7F)

/**
 * Compact, high-contrast "NEW" badge pill for featured menu actions and settings.
 */
@Composable
fun FeatureNewPill(
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.save_to_device_new_badge),
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(CircleShape)
            .background(FeaturedPillAccent.copy(alpha = 0.16f))
            .border(1.dp, FeaturedPillAccent.copy(alpha = 0.55f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = FeaturedPillAccent,
            fontSize = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.8.sp,
            maxLines = 1,
        )
    }
}

/**
 * Trailing indicator for "Save to device" buttons: displays a progress spinner while saving,
 * a check icon alongside the NEW pill once saved, or the NEW featured pill when idle.
 */
@Composable
fun SaveToDeviceTrailing(
    state: DeviceSaveState,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        when (state) {
            is DeviceSaveState.Saving -> {
                if (state.progress > 0f && state.progress < 1f) {
                    CircularProgressIndicator(
                        progress = { state.progress },
                        strokeWidth = 2.dp,
                        color = FeaturedPillAccent,
                        trackColor = Color.White.copy(alpha = 0.16f),
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = FeaturedPillAccent,
                        trackColor = Color.White.copy(alpha = 0.16f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            is DeviceSaveState.Saved -> {
                Icon(
                    painter = painterResource(R.drawable.check),
                    contentDescription = null,
                    tint = FeaturedPillAccent,
                    modifier = Modifier.size(18.dp),
                )
            }
            else -> Unit
        }
        FeatureNewPill()
    }
}

@Composable
fun saveToDeviceLabel(state: DeviceSaveState): String = when (state) {
    is DeviceSaveState.Saving -> stringResource(R.string.save_to_device_saving)
    is DeviceSaveState.Saved -> stringResource(R.string.save_to_device_saved)
    else -> stringResource(R.string.save_to_device)
}

/**
 * Observes the current [DeviceSaveState] for [songId] and returns an action lambda that handles
 * Android 7-9 storage permission automatically before invoking [com.mochyy.mochymusic.playback.DeviceAudioSaver.save].
 */
@Composable
fun rememberSaveToDeviceAction(
    songId: String?,
): Pair<DeviceSaveState, (DeviceSaveTrack) -> Unit> {
    val context = LocalContext.current
    val saver = LocalDownloadUtil.current.deviceAudioSaver
    val state by remember(saver, songId) {
        if (songId != null) saver.stateOf(songId) else flowOf(DeviceSaveState.Idle)
    }.collectAsState(initial = DeviceSaveState.Idle)

    var pendingTrack by remember { mutableStateOf<DeviceSaveTrack?>(null) }
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val track = pendingTrack
        pendingTrack = null
        if (granted && track != null) {
            saver.save(track)
        }
    }

    val trigger: (DeviceSaveTrack) -> Unit = { track ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingTrack = track
            legacyPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            saver.save(track)
        }
    }

    return state to trigger
}
