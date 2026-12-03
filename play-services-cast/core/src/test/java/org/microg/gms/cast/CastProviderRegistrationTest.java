/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast;

import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import androidx.mediarouter.media.MediaRouteProviderService;
import com.google.android.gms.cast.media.CastMediaRouteProviderService;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowPackageManager;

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
        pm.setNameForUid(10001, "org.example.castclient");
        pm.setNameForUid(10002, "com.google.android.videos");
        provider = new Messenger(service.onBind(new Intent(MediaRouteProviderService.SERVICE_INTERFACE)));
    }

    @Test
    public void onlyGoogleTvIsRejectedWhenPlayServicesProvidesCast() throws Exception {
        ResolveInfo googleCast = new ResolveInfo();
        googleCast.serviceInfo = new ServiceInfo();
        googleCast.serviceInfo.packageName = "com.google.android.gms";
        googleCast.serviceInfo.name = "com.google.android.gms.cast.media.CastMediaRoute2ProviderService_Persistent";
        pm.addResolveInfoForIntent(new Intent(MediaRouteProviderService.SERVICE_INTERFACE)
                .setPackage(googleCast.serviceInfo.packageName), googleCast);
        assertEquals(2, register(provider, 10001)); // SERVICE_MSG_REGISTERED
        assertEquals(0, register(provider, 10002)); // SERVICE_MSG_GENERIC_FAILURE
    }

    @Test
    public void googleTvRegistersWhenMicroGIsTheOnlyProvider() throws Exception {
        assertEquals(2, register(provider, 10002));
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
