/*
 * Copyright (C) 2013-2017 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.tools.selfcheck;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
// RE changes start
import android.os.Build;
// RE changes end
import android.util.Log;

import org.microg.tools.ui.R;

// RE changes start
import static android.Manifest.permission.ACCESS_BACKGROUND_LOCATION;
import static android.Manifest.permission.ACCESS_COARSE_LOCATION;
import static android.Manifest.permission.ACCESS_FINE_LOCATION;
// RE changes end
import static android.os.Build.VERSION_CODES.M;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Advisory;
import static org.microg.tools.selfcheck.SelfCheckGroup.Result.Positive;

@TargetApi(M)
public class PermissionCheckGroup implements SelfCheckGroup {
    // RE changes start
    public static final int REQUEST_PERMISSION = 1;
    public static final int REQUEST_PRECISE_UPGRADE = 2;
    // RE changes end
    private static final String TAG = "SelfCheckPerms";

    private String[] permissions;

    public PermissionCheckGroup(String... permissions) {
        this.permissions = permissions;
    }

    @Override
    public String getGroupName(Context context) {
        return context.getString(R.string.self_check_cat_permissions);
    }

    @Override
    public void doChecks(Context context, ResultCollector collector) {
        for (String permission : permissions) {
            doPermissionCheck(context, collector, permission);
        }
    }

    // This permission list is informative: the applications this self-check targets work without
    // these permissions, so a missing one gets its own row but must not fail the overall check.
    private void doPermissionCheck(Context context, ResultCollector collector, final String permission) {
        PackageManager pm = context.getPackageManager();
        try {
            PermissionInfo info = pm.getPermissionInfo(permission, 0);
            CharSequence permLabel = info.loadLabel(pm);
            // RE changes start
            boolean hasCoarse = context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean needsForeground = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && ACCESS_BACKGROUND_LOCATION.equals(permission)
                    && !hasCoarse
                    && context.checkSelfPermission(ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED;
            boolean requestsPrecise = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ACCESS_FINE_LOCATION.equals(permission);
            String[] requested = needsForeground || requestsPrecise
                    ? new String[]{ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION} : new String[]{permission};
            int requestCode = requestsPrecise && hasCoarse ? REQUEST_PRECISE_UPGRADE : REQUEST_PERMISSION;
            collector.addResult(context.getString(R.string.self_check_name_permission, permLabel),
                    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ? Positive : Advisory,
                    context.getString(needsForeground ? R.string.self_check_resolution_foreground_location
                            : R.string.self_check_resolution_permission),
                    fragment -> fragment.requestPermissions(requested, requestCode));
            // RE changes end
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, e);
        }
    }
}
