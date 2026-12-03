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

package com.google.android.gms.cast.media;

import org.microg.gms.cast.CastMediaRouteProvider;
// RE changes start
import org.microg.gms.common.Constants;
// RE changes end

// RE changes start
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
// RE changes end
import android.util.Log;

import androidx.mediarouter.media.MediaRouteProvider;
import androidx.mediarouter.media.MediaRouteProviderService;

public class CastMediaRouteProviderService extends MediaRouteProviderService {
    private static final String TAG = CastMediaRouteProviderService.class.getSimpleName();
    // RE changes start

    // Message codes from AndroidX MediaRouteProviderProtocol.
    private static final int CLIENT_MSG_REGISTER = 1;
    private static final int SERVICE_MSG_GENERIC_FAILURE = 0;

    @Override
    public IBinder onBind(Intent intent) {
        IBinder binder = super.onBind(intent);
        if (binder == null || !SERVICE_INTERFACE.equals(intent.getAction())) return binder;

        Messenger provider = new Messenger(binder);
        return new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public boolean sendMessageAtTime(Message message, long uptimeMillis) {
                // Forward on the Binder thread so AndroidX still receives the original caller's UID.
                try {
                    if (message.what == CLIENT_MSG_REGISTER && message.replyTo != null && googleTvHasCastProvider(message.sendingUid)) {
                        message.replyTo.send(Message.obtain(null, SERVICE_MSG_GENERIC_FAILURE, message.arg1, 0));
                    } else {
                        provider.send(message);
                    }
                    return true;
                } catch (RemoteException e) {
                    Log.w(TAG, "Could not deliver media route message", e);
                    return false;
                }
            }
        }).getBinder();
    }

    private boolean googleTvHasCastProvider(int uid) {
        if (!"com.google.android.videos".equals(getPackageManager().getNameForUid(uid))) return false;
        Intent googleCast = new Intent(SERVICE_INTERFACE).setPackage(Constants.GOOGLE_GMS_PACKAGE_NAME);
        return getPackageManager().resolveService(googleCast, 0) != null;
    }
    // RE changes end

    @Override
    public MediaRouteProvider onCreateMediaRouteProvider() {
        return new CastMediaRouteProvider(this);
    }
}
