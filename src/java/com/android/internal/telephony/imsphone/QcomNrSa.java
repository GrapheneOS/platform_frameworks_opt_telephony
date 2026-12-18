package com.android.internal.telephony.imsphone;

import static com.android.internal.telephony.imsphone.QcomTunnel.request;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.AsyncResult;
import android.os.Build;
import android.os.Message;
import android.provider.Settings;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteOrder;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

// For radios that reject N1 mode requests, use the same Qualcomm tunnel requests as
// QcomMotoExtTelephonyService, leaving call tracking and VoNR checks to ImsNrSaModeHandler.
final class QcomNrSa extends BroadcastReceiver {
    private static final String TAG = "QcomNrSa";
    private static final int GET_NR_DISABLE_MODE = 0x50048;
    private static final int SET_NR_DISABLE_MODE = 0x50049;
    private static final int BLOCK_NR5G_PLMN = 0x50054;
    private static final int UNBLOCK_NR5G_PLMN = 0x50055;
    private static final byte SA_DISABLED = 1;

    // Slots where a call holds SA off without a record, as the modem already had it off.
    private static final Set<Integer> HELD = ConcurrentHashMap.newKeySet();

    private final ScheduledExecutorService mWorker;
    private final Context mContext;
    private final int mPhoneId;
    private final Runnable mOnStorageRecovered;
    private volatile boolean mClosed;
    // Worker only. TeleService uses device-protected storage.
    private final SharedPreferences mRestore;
    private boolean mClearPending;
    private ScheduledFuture<?> mRetry;
    private Message mPendingRestore;
    private int mRetrySeconds = 5;

    QcomNrSa(Context context, int phoneId, Runnable onStorageRecovered) {
        mContext = context;
        mPhoneId = phoneId;
        mOnStorageRecovered = onStorageRecovered;
        mWorker = QcomTunnel.worker(phoneId);
        mRestore = record(context, phoneId);
        context.registerReceiver(this, new IntentFilter(Intent.ACTION_SHUTDOWN));
        // Recover an interrupted call if the phone process died before releasing the block.
        mWorker.execute(() -> restore(null));
    }

    void setEnabled(boolean enable, String operator, Message result) {
        mWorker.execute(() -> {
            if (mClosed) return;
            if (enable) {
                restore(result);
                return;
            }
            try {
                update(false, operator);
                cancelRetry();
                AsyncResult.forMessage(result, null, null);
            } catch (Exception e) {
                // A timeout or binder death can lose the acknowledgement after the modem acted.
                tryRestore(null);
                AsyncResult.forMessage(result, null, e);
            }
            result.sendToTarget();
        });
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        close(goAsync());
    }

    synchronized void close(PendingResult shutdown) {
        if (mClosed) {
            if (shutdown != null) shutdown.finish();
            return;
        }
        mClosed = true;
        mContext.unregisterReceiver(this);
        // Leave room in ShutdownThread's ten-second broadcast budget even if the worker
        // is still waiting for an earlier request. Pending restores survive reboot.
        var done = new CompletableFuture<Void>();
        if (shutdown != null) {
            done.completeOnTimeout(null, 7, TimeUnit.SECONDS).thenRun(shutdown::finish);
        }
        mWorker.execute(() -> {
            try {
                cancelRetry();
                try {
                    restoreOnce();
                } catch (Exception e) {
                    Log.w(TAG, "Retrying NR SA restore at shutdown", e);
                    restoreOnce();
                }
            } catch (Exception e) {
                Log.e(TAG, "Cannot restore NR SA at shutdown", e);
            } finally {
                done.complete(null);
            }
        });
    }

    private void cancelRetry() {
        if (mRetry != null) {
            mRetry.cancel(false);
            mRetry = null;
            mPendingRestore = null;
        }
    }

    // An incoming call should not have to wait out the recovery backoff. Keep the original
    // completion message so IMS reevaluates the latest call state when recovery succeeds.
    void expediteRestore() {
        mWorker.execute(() -> {
            if (!mClosed && mPendingRestore != null) tryRestore(mPendingRestore);
        });
    }

    private void restore(Message result) {
        cancelRetry();
        tryRestore(result);
    }

    private void tryRestore(Message result) {
        boolean retryingClear = mClearPending;
        try {
            restoreOnce();
            cancelRetry();
            // A call that started during the storage outage may need a fresh block.
            if (retryingClear && !mClosed) mOnStorageRecovered.run();
        } catch (Exception e) {
            Log.w(TAG, "Failed to restore NR SA", e);
            // Once the modem has replied, disk cleanup must not hold the IMS completion.
            mPendingRestore = mClearPending ? null : result;
            // A failed extra attempt must not postpone the scheduled retry.
            if (!mClosed && mRetry == null) {
                mRetry = mWorker.schedule(() -> {
                    if (!mClosed) restore(mPendingRestore);
                }, mRetrySeconds, TimeUnit.SECONDS);
                mRetrySeconds = Math.min(300, mRetrySeconds * 2);
            }
            if (!mClearPending) return;
        }
        // IMS defers call-state changes while this request is pending. A new call during
        // radio recovery must be reevaluated after the unblock actually succeeds.
        if (result != null) {
            AsyncResult.forMessage(result, null, null);
            result.sendToTarget();
        }
    }

    private void restoreOnce() throws Exception {
        if (mClearPending) clearRecord();
        if (mRestore.contains("mode") || mRestore.contains("plmn")) update(true, null);
        release();
    }

    private void release() {
        // The carrier's default may have changed during the call.
        if (HELD.remove(mPhoneId)) QcomModemConfig.reapplyNrMode(mContext, mPhoneId);
    }

    private void clearRecord() throws IOException {
        // SharedPreferences changes memory even if the synchronous disk write fails.
        // Retry only the deletion in that case, never the modem command.
        mClearPending = true;
        if (!mRestore.edit().clear().commit()) throw new IOException("Cannot clear NR state");
        mClearPending = false;
        cancelRetry();
        mRetrySeconds = 5;
    }

    private void update(boolean enable, String operator) throws Exception {
        if (mClearPending) clearRecord();
        try (var tunnel = new QcomTunnel(mContext, mPhoneId)) {
            // Finish any outstanding restore before starting another call, even on a new SIM.
            if (mRestore.contains("mode")) {
                // Leave SA off if that has become the carrier's default during the call.
                Byte carrier = QcomModemConfig.currentNrMode(mPhoneId);
                if (carrier == null || carrier != SA_DISABLED) {
                    byte prior = (byte) mRestore.getInt("mode", 0);
                    tunnel.send(request(SET_NR_DISABLE_MODE, 1).put(prior).array());
                }
                // For a default that changed during the call. Runs after this restore.
                QcomModemConfig.reapplyNrMode(mContext, mPhoneId);
            } else if (mRestore.contains("plmn")) {
                tunnel.send(plmnRequest(mRestore.getString("plmn", null), false));
            }
            if (mRestore.contains("mode") || mRestore.contains("plmn")) clearRecord();
            release();
            if (enable || mClosed) return;

            byte[] mode = tunnel.send(request(GET_NR_DISABLE_MODE, 0).array());
            if (mode == null || mode.length != 1 || mode[0] < 0 || mode[0] > 3) {
                throw new IOException("Cannot read NR mode");
            }
            if (mClosed) return;
            if (mode[0] == SA_DISABLED) {
                HELD.add(mPhoneId);
                return;
            }

            byte[] disable;
            var record = mRestore.edit();
            if (Settings.Global.getInt(mContext.getContentResolver(),
                    Settings.Global.AIRPLANE_MODE_ON, 0) != 0) {
                record.putInt("mode", mode[0]);
                disable = request(SET_NR_DISABLE_MODE, 1).put(SA_DISABLED).array();
            } else {
                record.putString("plmn", operator);
                disable = plmnRequest(operator, true);
            }
            if (!record.commit()) {
                clearRecord();
                throw new IOException("Cannot save NR state");
            }
            tunnel.send(disable);
        }
    }

    private static SharedPreferences record(Context context, int phoneId) {
        // Keep the existing per-device filename to recover pending restores across OTAs.
        return context.getSharedPreferences(Build.DEVICE + "_nr_sa_" + phoneId, Context.MODE_PRIVATE);
    }

    static boolean carrierModeDiffers(QcomTunnel tunnel, byte mode) throws Exception {
        return tunnel.differs(GET_NR_DISABLE_MODE, mode);
    }

    // Worker only. Applies the carrier's default mode, as Motorola's NRSwitcher does.
    static void setCarrierMode(Context context, int phoneId, QcomTunnel tunnel, byte mode,
            BooleanSupplier valid) throws Exception {
        // A call is holding SA off. Its restore applies a default that would turn SA on.
        if (mode != SA_DISABLED
                && (record(context, phoneId).contains("mode") || HELD.contains(phoneId))) {
            return;
        }
        if (valid.getAsBoolean()) tunnel.send(request(SET_NR_DISABLE_MODE, 1).put(mode).array());
    }

    private static byte[] plmnRequest(String operator, boolean block) {
        if (operator == null || !operator.matches("[0-9]{5,6}")) {
            throw new IllegalArgumentException("Missing SIM operator");
        }
        // Motorola uses a big-endian request header and little-endian MCC and MNC.
        var buf = block ? request(BLOCK_NR5G_PLMN, 24) : request(UNBLOCK_NR5G_PLMN, 6);
        buf.order(ByteOrder.LITTLE_ENDIAN)
                .putShort(Short.parseShort(operator.substring(0, 3)))
                .putShort(Short.parseShort(operator.substring(3)))
                .put((byte) (operator.length() == 6 ? 1 : 0)).put((byte) 0);
        if (block) {
            buf.putShort((short) 1).putInt(0xffffff0f).putLong(0).putInt(1);
        }
        return buf.array();
    }
}
