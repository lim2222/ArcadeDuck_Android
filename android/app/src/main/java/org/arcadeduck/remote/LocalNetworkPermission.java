// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * Android 16 local-network permission. Some API 36 builds do not define the
 * permission at all, in which case local network access is not restricted.
 */
public final class LocalNetworkPermission {
    public static final String PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK";

    private LocalNetworkPermission() {}

    private static boolean isDeclared(Context context) {
        try {
            context.getPackageManager().getPermissionInfo(PERMISSION, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static boolean has(Context context) {
        return Build.VERSION.SDK_INT < 36 || !isDeclared(context) ||
               context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Returns true if a permission request was started. */
    public static boolean request(Activity activity, int requestCode) {
        if (has(activity))
            return false;
        activity.requestPermissions(new String[]{PERMISSION}, requestCode);
        return true;
    }
}
