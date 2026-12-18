package com.android.internal.telephony.imsphone;

import android.content.Context;
import android.content.Intent;
import android.os.UserHandle;

import com.android.internal.infra.ServiceConnector;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

// Motorola OEM requests to the vendor RIL, sent the way QcomMotoExtTelephonyService does.
final class QcomTunnel implements AutoCloseable {
    private static final String PACKAGE = "com.qualcomm.qcrilmsgtunnel";

    // Serialize operations per modem, including across IMS phone recreation.
    private static final ConcurrentHashMap<Integer, ScheduledExecutorService> WORKERS =
            new ConcurrentHashMap<>();

    private final ServiceConnector.Impl<IQcrilMsgTunnel> mService;
    private final IQcrilMsgTunnel mTunnel;
    private final int mPhoneId;

    static ScheduledExecutorService worker(int phoneId) {
        return WORKERS.computeIfAbsent(phoneId,
                id -> Executors.newSingleThreadScheduledExecutor());
    }

    QcomTunnel(Context context, int phoneId) throws Exception {
        mPhoneId = phoneId;
        Intent intent = new Intent().setClassName(PACKAGE, PACKAGE + ".QcrilMsgTunnelService");
        mService = new ServiceConnector.Impl<IQcrilMsgTunnel>(context, intent, 0,
                UserHandle.USER_SYSTEM, IQcrilMsgTunnel.Stub::asInterface);
        try {
            mTunnel = mService.connect().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            mService.unbind();
            throw e;
        }
    }

    byte[] send(byte[] request) throws Exception {
        // The synchronous vendor method can wait forever when a slot is deactivated.
        var reply = new CompletableFuture<byte[]>();
        mTunnel.sendOemRilRequestRawAsync(request, new IOemHookCallback.Stub() {
            @Override
            public void onOemHookResponse(byte[] data, int id) {
                if (id == mPhoneId) reply.complete(data);
            }

            @Override
            public void onOemHookException(int id) {
                reply.completeExceptionally(new IOException("Request failed on slot " + id));
            }
        }, mPhoneId);
        return reply.get(5, TimeUnit.SECONDS);
    }

    // Whether a one-byte setting has to be written. Like Motorola's service, treats a value
    // that the modem doesn't report in one byte as different and an empty reply as 0.
    boolean differs(int getRequest, byte value) throws Exception {
        byte[] current;
        try {
            current = send(request(getRequest, 0).array());
        } catch (ExecutionException | TimeoutException e) {
            return true;
        }
        if (current == null || current.length == 0) return value != 0;
        return current.length > 1 || current[0] != value;
    }

    // Motorola uses a big-endian request header.
    static ByteBuffer request(int id, int length) {
        return ByteBuffer.allocate(8 + length).putInt(id).putInt(length);
    }

    @Override
    public void close() {
        mService.unbind();
    }
}
