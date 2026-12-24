package com.prajanova.agent.app

import android.Manifest
import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.host.apptools.notifications.NOTIFICATION_ACCESS_PERMISSION
import com.prajanova.agent.host.phone.ACCESSIBILITY_PERMISSION
import com.prajanova.agent.host.phone.DND_ACCESS_GRANT
import com.prajanova.agent.host.phone.SHIZUKU_PERMISSION
import com.prajanova.agent.host.phone.WRITE_SETTINGS_GRANT

/**
 * The runtime permission a turn's card asks for that [MainActivity] requests by itself, as (turnId, permission,
 * requestSeq). Special access (Shizuku, all files, notification access, screen control, write settings, DND) is
 * never asked for automatically: only from the card's Allow tap.
 */
internal fun autoPromptKey(item: ThreadItem.AgentItem?): Triple<Long, String, Long>? {
    if (item == null) return null
    val perm = (item.card as? AgentCard.NeedsPermission)
        ?: ((item.card as? AgentCard.Stream)?.toolCard as? AgentCard.NeedsPermission)
        ?: return null
    if (perm.permission == SHIZUKU_PERMISSION || perm.permission == Manifest.permission.MANAGE_EXTERNAL_STORAGE ||
        perm.permission == NOTIFICATION_ACCESS_PERMISSION || perm.permission == ACCESSIBILITY_PERMISSION ||
        perm.permission == WRITE_SETTINGS_GRANT || perm.permission == DND_ACCESS_GRANT
    ) return null
    return Triple(item.turnId, perm.permission, perm.requestSeq)
}
