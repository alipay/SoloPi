package com.alipay.pi.service.display;

import android.view.Surface;
import android.os.IBinder;
import android.content.Intent;

interface IDisplayHelper {
    int[] identity();
    int createDisplay(in Surface surface, int width, int height, int dpi, IBinder client, boolean allowTopFocus, String displayName);
    void releaseOwnedDisplay();
    void releaseDisplay(int displayId);
    int taskRestoreStatus();
    boolean pressKey(int displayId, int keyCode);
    long[] pasteText(int displayId, String targetPackage, String text, boolean verifyDraft);
    int startActivity(int displayId, in Intent intent);
    int fixtureTaskId(int displayId);
    boolean fixtureKey(int displayId, int taskId, int keyCode);
    boolean focusFixtureTask(int displayId);
    boolean pinTakeoverTask(int displayId);
    int transferTakeoverTask(int displayId, boolean toUser);
    void forgetTakeoverTask(int displayId);
    void shutdown();
}
