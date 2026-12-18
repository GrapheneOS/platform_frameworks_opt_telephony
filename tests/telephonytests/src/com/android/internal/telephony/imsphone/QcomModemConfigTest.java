package com.android.internal.telephony.imsphone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.os.PersistableBundle;
import android.telephony.CarrierConfigManager;

import org.junit.Test;

public class QcomModemConfigTest {
    private static PersistableBundle nr(int... availabilities) {
        var config = new PersistableBundle();
        config.putIntArray(CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY,
                availabilities);
        return config;
    }

    @Test
    public void nrModeFollowsCarrierAvailabilities() {
        assertNull(QcomModemConfig.nrMode(new PersistableBundle()));
        assertNull(QcomModemConfig.nrMode(nr()));
        assertEquals(Byte.valueOf((byte) 0), QcomModemConfig.nrMode(nr(1, 2)));
        assertEquals(Byte.valueOf((byte) 1), QcomModemConfig.nrMode(nr(1)));
        assertEquals(Byte.valueOf((byte) 2), QcomModemConfig.nrMode(nr(2)));
    }

    @Test
    public void nrModeUsesMotorolaDefault() {
        var config = nr(1, 2);
        config.putInt("moto_user_default_nr_mode", 1);
        assertEquals(Byte.valueOf((byte) 1), QcomModemConfig.nrMode(config));
        config.putInt("moto_user_default_nr_mode", 3);
        assertNull(QcomModemConfig.nrMode(config));

        // Carriers without NR are left alone, as in NRSwitcher.
        config = nr();
        config.putInt("moto_user_default_nr_mode", 1);
        assertNull(QcomModemConfig.nrMode(config));
    }

    @Test
    public void voiceDomainFollowsImsVoice() {
        var config = new PersistableBundle();
        assertEquals(Byte.valueOf((byte) 3), QcomModemConfig.voiceDomain(config, true));
        assertEquals(Byte.valueOf((byte) 0), QcomModemConfig.voiceDomain(config, false));
        config.putBoolean("moto_voice_domain_pref_ignore_bool", true);
        assertNull(QcomModemConfig.voiceDomain(config, true));
    }
}
