package com.android.internal.telephony.imsphone;

@Descriptor(value="com.qualcomm.qcrilhook.IOemHookCallback")
interface IOemHookCallback {
    void onOemHookResponse(in byte[] response, int phoneId);
    void onOemHookException(int phoneId);
}
