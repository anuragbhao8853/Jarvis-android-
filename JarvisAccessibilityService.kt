package app.voicehelper

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Automatically taps WhatsApp's Send button after a voice command opens a chat.
 * Guarded by a short 12-second one-shot window so normal chats are never affected.
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isArmed()) return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        val root = rootInActiveWindow ?: return
        val sendNode = findSendButton(root) ?: return

        if (sendNode.isClickable && sendNode.isEnabled) {
            disarm()
            sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val ids = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send",
        )
        for (id in ids) {
            val matches = root.findAccessibilityNodeInfosByViewId(id)
            if (!matches.isNullOrEmpty()) return matches.first()
        }
        val byText = root.findAccessibilityNodeInfosByText("Send")
        return byText?.firstOrNull { it.isClickable }
    }

    override fun onInterrupt() {
        disarm()
    }

    companion object {
        @Volatile
        private var armedUntilMs: Long = 0L

        fun armAutoSend(windowMs: Long = 12_000L) {
            armedUntilMs = System.currentTimeMillis() + windowMs
        }

        private fun isArmed(): Boolean = System.currentTimeMillis() <= armedUntilMs

        private fun disarm() {
            armedUntilMs = 0L
        }
    }
}
