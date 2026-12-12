package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.debs.kalog.feature.chat.domain.model.AvatarSpec
import org.debs.kalog.feature.chat.presentation.components.AvatarBadge
import org.debs.kalog.feature.chat.data.repository.buildAvatarAccent
import org.debs.kalog.feature.chat.data.repository.buildAvatarInitials
import org.debs.kalog.feature.chat.domain.model.ChatParticipant
import org.debs.kalog.feature.chat.localization.chatLocalized

internal data class VoiceAttendee(val user: String, val name: String, val voiceLevel: Float = 0f, val sharing: Boolean = false)

@Composable
internal fun LiveScreenBadge() {
    Text(chatLocalized("LIVE", "В ЭФИРЕ"), Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
        .background(MaterialTheme.colorScheme.error).padding(horizontal = 4.dp, vertical = 1.dp),
        color = MaterialTheme.colorScheme.onError, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

@Composable
internal fun WorkspaceAvatar(seed: String, name: String, size: Dp, voiceLevel: Float? = null) {
    val avatar = AvatarSpec(buildAvatarInitials(name), buildAvatarAccent(seed), seed)
    if (voiceLevel == null) {
        AvatarBadge(avatar, Modifier.size(size))
        return
    }
    val strength = animateFloatAsState(voiceLevel, tween(if (voiceLevel > 0f) 75 else 310), label = "voice level")
    val green = if (MaterialTheme.colorScheme.surface.luminance() < .45f) Color(0xFF46C879) else Color(0xFF217A46)
    val speakingLabel = chatLocalized("Speaking", "Говорит")
    AvatarBadge(avatar, Modifier.size(size).semantics {
        if (voiceLevel > 0f) stateDescription = speakingLabel
    }.drawBehind {
        val level = strength.value
        if (level > .001f && this.size.minDimension > 0f) {
            val rim = this.size.minDimension / 2f
            val maxSpread = minOf(6.dp.toPx(), rim * .30f)
            val spread = maxSpread * (.4f + .6f * level)
            val radius = rim + spread
            val rimEnd = (rim + minOf(1.75.dp.toPx(), spread * .42f)) / radius
            val color = green.copy(alpha = level)
            drawCircle(Brush.radialGradient(0f to color, rimEnd to color, 1f to green.copy(alpha = 0f),
                center = center, radius = radius), radius)
        }
    })
}

@Composable
internal fun ChannelMembers(
    people: List<ChatParticipant>?,
    online: Set<String>?,
    voice: Map<String, VoiceAttendee>,
    unavailable: Boolean,
    retry: () -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
) {
    Column(modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(chatLocalized("Members", "Участники") + (people?.let { " — " + it.size } ?: ""), Modifier.weight(1f),
                style = if (onClose == null) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onClose != null) IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, chatLocalized("Close members", "Закрыть список участников"))
            }
        }
        if (unavailable) {
            Text(chatLocalized("Member list unavailable", "Список участников недоступен"), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = retry) { Text(chatLocalized("Retry", "Повторить")) }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(people.orEmpty(),key = { it.userId }) { person ->
                val profile = LocalChatProfile.current
                val name = if (person.isCurrentUser || person.userId == profile.id) profile.name else org.debs.kalog.feature.chat.presentation.components.profileName(person.userId, person.displayName)
                val attendee = voice[person.userId]
                val isOnline = online?.contains(person.userId)
                val presence = when (isOnline) {
                    true -> chatLocalized("Online", "В сети")
                    false -> chatLocalized("Offline", "Не в сети")
                    null -> null
                }
                ParticipantVolumeMenu(person.userId, name, enabled = attendee != null && !person.isCurrentUser) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp),verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            WorkspaceAvatar(person.userId, name, 32.dp, attendee?.voiceLevel)
                            if (isOnline != null) {
                                val surface = MaterialTheme.colorScheme.surface
                                val ink = if (isOnline) {
                                    if (surface.luminance() < 0.45f) Color(0xFF46C879) else Color(0xFF217A46)
                                } else MaterialTheme.colorScheme.outline
                                Box(Modifier.align(Alignment.BottomEnd).size(12.dp).background(surface, CircleShape)
                                    .padding(2.dp).border(2.dp, ink, CircleShape)
                                    .background(if (isOnline) ink else surface, CircleShape))
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium,
                                style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurface)
                            val activity = if (attendee != null) chatLocalized("In voice", "В голосовой") else null
                            val status = listOfNotNull(presence, activity).joinToString(" · ")
                            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

