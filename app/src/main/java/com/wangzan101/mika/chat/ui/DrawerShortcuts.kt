package com.wangzan101.mika.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType

private val FooterEntryShape = RoundedCornerShape(14.dp)

/** 底部的设置:浅灰圆底的齿轮 + 文字。 */
@Composable
internal fun SettingsEntry(onClick: () -> Unit) {
    DrawerFooterEntry(MikaIcons.Gear, stringResource(R.string.settings_title), "drawer-settings", onClick)
}

@Composable
internal fun DrawerFooterEntry(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val c = MikaTheme.colors
    Row(
        Modifier.height(46.dp).clip(FooterEntryShape).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(c.fill), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(18.dp), tint = c.ink)
        }
        Text(label, style = MikaType.Body, color = c.ink)
    }
}
