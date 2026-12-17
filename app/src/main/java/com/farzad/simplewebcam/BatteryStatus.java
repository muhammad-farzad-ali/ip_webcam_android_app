package com.farzad.simplewebcam;

import android.content.Context;
import android.content.Intent;
import android.os.BatteryManager;

/**
 * Formats the battery percentage and power state from an {@link Intent#ACTION_BATTERY_CHANGED}
 * broadcast.
 */
final class BatteryStatus {

    private BatteryStatus() {
    }

    static String describe(Context context, Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        String power = describePower(context, status, plugged);

        if (level < 0 || scale <= 0) {
            return context.getString(R.string.battery_status_unknown, power);
        }
        int percent = Math.max(0, Math.min(100, (level * 100 + scale / 2) / scale));
        return context.getString(R.string.battery_status, percent, power);
    }

    private static String describePower(Context context, int status, int plugged) {
        String source = powerSource(context, plugged);
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
            return source == null
                    ? context.getString(R.string.power_charging)
                    : context.getString(R.string.power_charging_source, source);
        }
        if (status == BatteryManager.BATTERY_STATUS_FULL) {
            return source == null
                    ? context.getString(R.string.power_full)
                    : context.getString(R.string.power_full_source, source);
        }
        if (plugged != 0) {
            return context.getString(R.string.power_plugged_not_charging);
        }
        return context.getString(R.string.power_on_battery);
    }

    private static String powerSource(Context context, int plugged) {
        switch (plugged) {
            case BatteryManager.BATTERY_PLUGGED_AC:
                return context.getString(R.string.power_source_ac);
            case BatteryManager.BATTERY_PLUGGED_USB:
                return context.getString(R.string.power_source_usb);
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return context.getString(R.string.power_source_wireless);
            default:
                return plugged != 0 ? context.getString(R.string.power_source_other) : null;
        }
    }
}
