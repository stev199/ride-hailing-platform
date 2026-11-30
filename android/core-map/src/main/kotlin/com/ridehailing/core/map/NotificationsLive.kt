package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.NotificationDto
import com.ridehailing.core.data.notifications.NotificationFrame
import com.ridehailing.core.data.notifications.NotificationRepository
import com.ridehailing.core.data.notifications.NotificationSocket
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * P9-1 LIVE notification banner state (the in-app banner half of the row; the inbox
 * card carries the stored history). The socket is transport-only: rows are always
 * stored server-side, quiet hours are evaluated THERE (the client renders whatever
 * the server pushes - no client-side mute logic to drift). A shown id is deduped for
 * the session, so the reconnect's unread replay never resurfaces a row that was just
 * displayed; a genuinely unread row DOES resurface after an app restart (honest).
 */
@HiltViewModel
class NotificationsLiveViewModel @Inject constructor(
    private val socket: NotificationSocket,
    private val notifications: NotificationRepository,
    private val auth: com.ridehailing.core.data.network.AuthRepository,
) : ViewModel() {

    data class Banner(
        val id: String,
        val category: String,
        val title: String,
        val body: String,
    )

    private val _banner = MutableStateFlow<Banner?>(null)
    val banner = _banner.asStateFlow()

    /** Session-scoped dedup: a shown id never resurfaces while the app lives. */
    private val shown = java.util.Collections.synchronizedSet(HashSet<String>())

    init {
        viewModelScope.launch {
            // Only connect once a session exists (signed-out socket is an empty flow
            // anyway - waiting here avoids a 3s retry spin while logged out).
            auth.sessionFlow
                .map { it.accessToken?.takeIf { token -> token.isNotEmpty() } }
                .distinctUntilChanged()
                .filter { it != null }
                .collect { live() }
        }
    }

    /**
     * Connect-retry loop (ChatSocket contract): one frames() collect = one connection;
     * the server close / a drop completes the flow and this loop reconnects after a
     * short pause. The server replays unread rows, [shown] keeps them from re-bannering.
     * VM death cancels the collecting coroutine straight out of collect - no isActive
     * polling needed.
     */
    private suspend fun live() {
        while (true) {
            socket.frames().collect { frame ->
                if (frame is NotificationFrame.Push) {
                    val n = frame.notification
                    val fresh = shown.add(n.id)
                    if (fresh) _banner.value = n.toBanner()
                }
            }
            delay(3_000) // connection lost - pause, then reconnect (replay deduped)
        }
    }

    /** Explicit dismissal (banner tap): mark the row read - 409 already_read is fine. */
    fun dismiss(markRead: Boolean) {
        val current = _banner.value
        _banner.update { null }
        if (current != null && markRead) {
            viewModelScope.launch {
                notifications.markRead(current.id) // Result ignored: read receipt is best-effort here
            }
        }
    }

    private fun NotificationDto.toBanner() = Banner(
        id = id, category = category, title = title, body = body,
    )
}

/**
 * P9-1 in-app banner (both apps, floating over the app shell). Tap dismisses AND
 * marks read; the X dismisses without touching the row (it stays unread and honestly
 * resurfaces on the next connect); a timeout auto-dismisses WITHOUT marking read -
 * an ignored notification is still unread. Quiet hours never lose rows: the server
 * keeps storing, the inbox card shows everything.
 */
@Composable
fun NotificationBannerHost(vm: NotificationsLiveViewModel = hiltViewModel()) {
    val banner by vm.banner.collectAsState()
    val current = banner
    LaunchedEffect(current?.id) {
        if (current != null) {
            delay(6_000)
            vm.dismiss(markRead = false)
        }
    }
    current?.let { b ->
        NotificationBanner(banner = b, onDismiss = { vm.dismiss(markRead = false) }, onOpen = { vm.dismiss(markRead = true) })
    }
}

@Composable
fun NotificationBanner(
    banner: NotificationsLiveViewModel.Banner,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
) {
    Card(
        onClick = onOpen,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics { testTag = "notif_banner" },
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${notificationCategoryLabel(banner.category)} · ${banner.title}",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { testTag = "notif_banner_title" },
                )
                Text(
                    text = banner.body,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_banner_body" },
                )
            }
            IconButton(onClick = onDismiss, modifier = Modifier.semantics { testTag = "notif_banner_dismiss" }) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(R.string.notif_dismiss),
                )
            }
        }
    }
}
