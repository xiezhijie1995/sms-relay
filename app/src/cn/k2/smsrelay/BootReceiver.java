package cn.k2.smsrelay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        Cfg.init(c);
        Util.log("Boot", "收到开机/更新广播，拉起服务");
        RelayService.start(c, RelayService.ACTION_TICK);
    }
}
