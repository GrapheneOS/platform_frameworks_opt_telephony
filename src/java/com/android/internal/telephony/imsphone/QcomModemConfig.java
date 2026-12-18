package com.android.internal.telephony.imsphone;

import static com.android.internal.telephony.imsphone.QcomTunnel.request;

import android.content.Context;
import android.content.res.Resources;
import android.os.PersistableBundle;
import android.telephony.CarrierConfigManager;
import android.util.Log;

import com.android.internal.R;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.util.ArrayUtils;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Carrier defaults that Motorola's IMS app and NRSwitcher write to the modem. Carrier modem
 * configs don't always carry them: some leave voice on CS only for carriers with VoLTE.
 */
public final class QcomModemConfig {
    private static final String TAG = "QcomModemConfig";

    private static final int GET_VOICE_DOMAIN = 0x50040;
    private static final int SET_VOICE_DOMAIN = 0x50041;
    private static final byte CS_ONLY = 0;
    private static final byte IMS_PREFERRED = 3;
    // The tunnel service and the RIL can still be starting after a phone process restart.
    private static final int[] RETRY_SECONDS = {5, 30, 120};

    private record Settings(Byte voiceDomain, Byte nrMode, BooleanSupplier sameSim) {}

    private static final ConcurrentHashMap<Integer, Settings> LATEST = new ConcurrentHashMap<>();
    // A modem that's slow to answer here shouldn't hold up QcomNrSa's requests: only an
    // NR mode write goes to its worker.
    private static final ConcurrentHashMap<Integer, ScheduledExecutorService> WORKERS =
            new ConcurrentHashMap<>();

    private QcomModemConfig() {}

    public static boolean isSupported() {
        return Resources.getSystem().getBoolean(R.bool.config_use_qcom_radio_tunnel);
    }

    /**
     * @param config carrier config of a loaded SIM
     * @param imsVoice whether the platform allows VoLTE or Wi-Fi calling for the carrier
     * @param sameSim whether that SIM is still the loaded one, callable from any thread
     */
    public static void update(Context context, int phoneId, PersistableBundle config,
            boolean imsVoice, BooleanSupplier sameSim) {
        var settings = new Settings(voiceDomain(config, imsVoice), nrMode(config), sameSim);
        LATEST.put(phoneId, settings);
        apply(context, phoneId, settings);
    }

    public static void cancel(int phoneId) {
        LATEST.remove(phoneId);
    }

    // For QcomNrSa to restore to after a call.
    static Byte currentNrMode(int phoneId) {
        var settings = LATEST.get(phoneId);
        return settings != null && settings.sameSim.getAsBoolean() ? settings.nrMode : null;
    }

    // For an NR mode that QcomNrSa put off until the end of a call.
    static void reapplyNrMode(Context context, int phoneId) {
        var settings = LATEST.get(phoneId);
        if (settings != null && settings.nrMode != null) {
            apply(context, phoneId, settings, false, 0);
        }
    }

    private static void apply(Context context, int phoneId, Settings settings) {
        if (settings.voiceDomain != null) apply(context, phoneId, settings, true, 0);
        if (settings.nrMode != null) apply(context, phoneId, settings, false, 0);
    }

    private static void apply(Context context, int phoneId, Settings settings, boolean voice,
            int attempt) {
        var worker = WORKERS.computeIfAbsent(phoneId,
                id -> Executors.newSingleThreadScheduledExecutor());
        worker.schedule(() -> {
            // The SIM can be replaced while a request is waiting for the modem, and
            // the new one's carrier config takes a while to arrive.
            BooleanSupplier valid = () -> LATEST.get(phoneId) == settings
                    && settings.sameSim.getAsBoolean();
            if (!valid.getAsBoolean()) return;
            try (var tunnel = new QcomTunnel(context, phoneId)) {
                if (!voice) {
                    if (QcomNrSa.carrierModeDiffers(tunnel, settings.nrMode)) {
                        QcomTunnel.worker(phoneId).submit(() -> {
                            QcomNrSa.setCarrierMode(context, phoneId, tunnel, settings.nrMode,
                                    valid);
                            return null;
                        }).get();
                    }
                } else if (tunnel.differs(GET_VOICE_DOMAIN, settings.voiceDomain)
                        && valid.getAsBoolean()) {
                    tunnel.send(request(SET_VOICE_DOMAIN, 1).put(settings.voiceDomain).array());
                }
            } catch (Exception e) {
                Log.w(TAG, "Cannot set the " + (voice ? "voice domain" : "NR mode") + " on slot "
                        + phoneId, e);
                if (attempt < RETRY_SECONDS.length) {
                    apply(context, phoneId, settings, voice, attempt + 1);
                }
            }
        }, attempt == 0 ? 0 : RETRY_SECONDS[attempt - 1], TimeUnit.SECONDS);
    }

    /** ImsConfigImpl#setVoiceDomainSetting in Motorola's build of the Qualcomm IMS app. */
    @VisibleForTesting
    public static Byte voiceDomain(PersistableBundle config, boolean imsVoice) {
        if (config.getBoolean("moto_voice_domain_pref_ignore_bool")) return null;
        return imsVoice ? IMS_PREFERRED : CS_ONLY;
    }

    /**
     * ExtTelephonyUtils#getCurrentNRModeDefaultValue: 0 keeps SA and NSA on, 1 turns SA off
     * and 2 turns NSA off. There's no user setting to take precedence here.
     */
    @VisibleForTesting
    public static Byte nrMode(PersistableBundle config) {
        int[] nr = config.getIntArray(CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY);
        boolean nsa = ArrayUtils.contains(nr, CarrierConfigManager.CARRIER_NR_AVAILABILITY_NSA);
        boolean sa = ArrayUtils.contains(nr, CarrierConfigManager.CARRIER_NR_AVAILABILITY_SA);
        if (!nsa && !sa) return null;
        int mode = config.getInt("moto_user_default_nr_mode", -1);
        if (mode == -1) mode = !sa ? 1 : !nsa ? 2 : 0;
        return mode >= 0 && mode <= 2 ? (byte) mode : null;
    }
}
