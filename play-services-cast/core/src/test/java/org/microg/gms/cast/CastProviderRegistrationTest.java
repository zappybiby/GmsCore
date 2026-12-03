/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;

import androidx.mediarouter.media.MediaRouteProviderService;

import com.google.android.gms.cast.media.CastMediaRouteProviderService;

import org.junit.Test;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 28)
public class CastProviderRegistrationTest {
    private ShadowPackageManager pm;
    private Messenger provider;

    @Before
    public void setUp() {
        CastMediaRouteProviderService service = Robolectric.buildService(CastMediaRouteProviderService.class).create().get();
        pm = shadowOf(service.getPackageManager());
        installClient(pm, "app.morphe.android.youtube", 10001, service.getPackageName());
        installClient(pm, "com.google.android.videos", 10002, null);
        provider = new Messenger(service.onBind(new Intent(MediaRouteProviderService.SERVICE_INTERFACE)));
    }

    @Test
    public void onlyTheClientThatTargetsMicroGRegistersWhenBothProvidersAreAvailable() throws Exception {
        ResolveInfo googleCast = new ResolveInfo();
        googleCast.serviceInfo = new ServiceInfo();
        googleCast.serviceInfo.packageName = "com.google.android.gms";
        googleCast.serviceInfo.name = "com.google.android.gms.cast.media.CastMediaRoute2ProviderService_Persistent";
        googleCast.serviceInfo.applicationInfo = new ApplicationInfo();
        googleCast.serviceInfo.applicationInfo.packageName = googleCast.serviceInfo.packageName;
        pm.addResolveInfoForIntent(new Intent(MediaRouteProviderService.SERVICE_INTERFACE)
                .setPackage(googleCast.serviceInfo.packageName), googleCast);
        assertEquals(2, register(provider, 10001)); // SERVICE_MSG_REGISTERED
        assertEquals(0, register(provider, 10002)); // SERVICE_MSG_GENERIC_FAILURE
    }

    @Test
    public void stockClientRegistersWhenMicroGIsTheOnlyProvider() throws Exception {
        assertEquals(2, register(provider, 10002));
    }

    private static void installClient(ShadowPackageManager pm, String name, int uid, String microG) {
        PackageInfo info = new PackageInfo();
        info.packageName = name;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = name;
        info.applicationInfo.uid = uid;
        if (microG != null) {
            info.applicationInfo.metaData = new Bundle();
            info.applicationInfo.metaData.putString("app.revanced.MICROG_PACKAGE_NAME", microG);
        }
        pm.installPackage(info);
        pm.setPackagesForUid(uid, name);
    }

    private static int register(Messenger provider, int uid) throws Exception {
        List<Integer> replies = new ArrayList<>();
        Handler callback = new Handler(Looper.getMainLooper(), reply -> replies.add(reply.what));
        Message register = Message.obtain(null, 1, 1, 1); // CLIENT_MSG_REGISTER, request ID, client version
        register.replyTo = new Messenger(callback);
        ShadowBinder.setCallingUid(uid);
        provider.send(register);
        shadowOf(Looper.getMainLooper()).idle();
        return replies.get(0);
    }
}
