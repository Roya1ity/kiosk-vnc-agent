/*
 * DroidVNC-NG broadcast receiver that listens for boot-completed events
 * and starts MainService in turn.
 *
 * Author: Christian Beier <info@christianbeier.net>
 *
 * Copyright (C) 2020, 2023 Kitchen Armor.
 *
 * Modified 2026-12 for kiosk-vnc-agent (changed spots are marked "FORK:"; see README.md):
 * at boot, starts only the relay link (kioskagent.AgentService) instead of the VNC server.
 *
 * You can redistribute and/or modify this program under the terms of the
 * GNU General Public License version 2 as published by the Free Software
 * Foundation.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place Suite 330, Boston, MA 02111-1307, USA.
 */

package net.christianbeier.droidvnc_ng.autostart;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import kioskagent.AgentService;

/*
 * FORK: 원본은 부팅 때 VNC 서버(화면 보내기)를 바로 켰다. 이 판은 중계기 대기 연결(AgentService)만 켠다.
 * 화면 보내기는 직원이 CRM에서 [접속]을 눌렀을 때만 시작한다.
 */
public class OnBootReceiver extends BroadcastReceiver {

    private static final String TAG = "OnBootReceiver";

    public void onReceive(Context context, Intent arg1) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(arg1.getAction())) {
            Log.i(TAG, "onReceive: boot completed, starting agent");
            AgentService.startIfProvisioned(context.getApplicationContext(), "boot");
        }
    }

}
