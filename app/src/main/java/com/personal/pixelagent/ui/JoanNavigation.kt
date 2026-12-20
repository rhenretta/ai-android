package com.personal.pixelagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Newspaper
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.personal.pixelagent.R

internal enum class Page { TODAY, CHAT, SPAM, HISTORY, HELD, FOR_YOU }

@Composable
internal fun JoanLayout(
    status: String, connected: Boolean, page: Page, canBrowse: Boolean,
    controls: () -> Unit, navigate: (Page) -> Unit, content: @Composable ColumnScope.() -> Unit
) {
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val screen = LocalConfiguration.current
    val short = screen.screenHeightDp < 520
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 680.dp).fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 20.dp)
            ) {
                if (!keyboard || !short) {
                    JoanHeader(
                        status, connected, short = (short || keyboard) && screen.screenWidthDp >= 400,
                        home = { navigate(Page.TODAY) }, controls = controls
                    )
                }
                content()
                if (!keyboard) JoanNavigation(page, canBrowse, short, navigate)
            }
        }
    }
}

@Composable
internal fun JoanHeader(
    status: String, connected: Boolean, short: Boolean, home: () -> Unit, controls: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (short) 4.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.heightIn(min = 48.dp).clickable(
                    role = Role.Button, onClickLabel = "Go to Today", onClick = home
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painterResource(R.drawable.ic_agent_shield), null,
                    Modifier.size(if (short) 28.dp else 36.dp), tint = colors.primary
                )
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "Joan", style = if (short) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge,
                        color = colors.primary
                    )
                    if (!short) ConnectionStatus(status, connected)
                }
            }
        }
        if (short) {
            ConnectionStatus(status, connected)
            Spacer(Modifier.width(12.dp))
        }
        FilledTonalIconButton(
            onClick = controls, modifier = Modifier.size(48.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = colors.surfaceContainer, contentColor = colors.onSurface
            )
        ) {
            Icon(Icons.Outlined.Tune, "Settings and rules")
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
}

@Composable
private fun ConnectionStatus(status: String, connected: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.size(7.dp).background(if (connected) colors.primary else colors.tertiary, CircleShape))
        Text(status, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun JoanNavigation(page: Page, canBrowse: Boolean, short: Boolean, onSelect: (Page) -> Unit) {
    val active = when (page) {
        Page.CHAT -> Page.CHAT
        Page.FOR_YOU -> Page.FOR_YOU
        else -> Page.TODAY
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        Modifier.fillMaxWidth().selectableGroup().padding(vertical = if (short) 0.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        @Composable
        fun RowScope.Destination(target: Page, label: String, icon: ImageVector) {
            val selected = active == target
            val colors = MaterialTheme.colorScheme
            val tint = if (selected) colors.primary else colors.onSurfaceVariant
            Column(
                modifier = Modifier.weight(1f).heightIn(min = if (short) 48.dp else 64.dp)
                    .selectable(selected, role = Role.Tab, onClick = { onSelect(target) }),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
            ) {
                if (!short) {
                    Box(
                        Modifier.size(58.dp, 32.dp).clip(CircleShape)
                            .background(if (selected) colors.primaryContainer else colors.surface),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(icon, null, Modifier.size(22.dp), tint)
                    }
                }
                Text(
                    label, textAlign = TextAlign.Center, color = tint,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
        Destination(Page.TODAY, "Today", Icons.Outlined.Today)
        if (canBrowse) Destination(Page.FOR_YOU, "For You", Icons.Outlined.Newspaper)
        Destination(Page.CHAT, "Chat", Icons.Outlined.Forum)
    }
}
