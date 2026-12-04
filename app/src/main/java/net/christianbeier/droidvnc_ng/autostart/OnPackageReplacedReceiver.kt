/*
 * droidVNC-NG (GPL-2.0) file.
 *
 * Modified 2026-12 for kiosk-vnc-agent (changed spots are marked "FORK:"; see README.md):
 * after an app update, restarts only the relay link (kioskagent.AgentService), not screen capture.
 */

package net.christianbeier.droidvnc_ng.autostart

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kioskagent.AgentService

/*
 * Broadcast receiver that's being triggered when the package is replaced/updated.
 * FORK: 업데이트 뒤에는 중계기 대기 연결(AgentService)만 다시 켠다. 화면 보내기는 켜지 않는다.
 */
class OnPackageReplacedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OnPackageReplacedReceiver"
    }

    override fun onReceive(context: Context, arg: Intent) {
        if (arg.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i(TAG, "onReceive: package replaced, starting agent")
            AgentService.startIfProvisioned(context.applicationContext, "update")
        }
    }
}
