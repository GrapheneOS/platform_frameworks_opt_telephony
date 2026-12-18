package com.android.internal.telephony.imsphone;

import com.android.internal.telephony.imsphone.IOemHookCallback;

@Descriptor(value="com.qualcomm.qcrilmsgtunnel.IQcrilMsgTunnel")
interface IQcrilMsgTunnel {
    void sendOemRilRequestRawAsync(in byte[] request, IOemHookCallback callback, int phoneId) = 1;
}
