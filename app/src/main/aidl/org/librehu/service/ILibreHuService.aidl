package org.librehu.service;

import android.os.Bundle;

import org.librehu.service.ILibreHuCallback;

/**
 * Public API of LibreHU-service (bind with action org.librehu.service.BIND, package org.librehu.service,
 * permission org.librehu.permission.HEADUNIT).
 *
 * Vehicle flags: see the FLAG_* constants of org.librehu.service.LibreHu.
 * Ranges: volume 0..getMaxVolume(), tone 0..20 (10 = flat), balance/fade 0..60 (30 = centre, balance 0 = left,
 * fade 0 = front), loudness 0..15, subwoofer level 0..12 (-5..+7 dB).
 */
interface ILibreHuService {
    int getApiVersion();

    /** Human readable state of the hardware link (for diagnostics). */
    String getStatus();

    String getMcuVersion();
    int getVehicleFlags();

    int getVolume();
    int getMaxVolume();
    void setVolume(int step);
    boolean isMuted();
    void setMuted(boolean muted);

    /** [bass, middle, treble] */
    int[] getTone();
    void setTone(int bass, int middle, int treble);

    /** [balance, fade] */
    int[] getBalanceFade();
    void setBalanceFade(int balance, int fade);

    int getLoudness();
    void setLoudness(int level);

    boolean isSubwooferOn();
    int getSubwooferLevel();
    void setSubwoofer(boolean on, int level);

    boolean isExternalAmpEnabled();
    void setExternalAmpEnabled(boolean enabled);

    /** Raw frame to the MCU (JAC_V1 command and data, framing and checksum added by the service). */
    void sendMcuFrame(int cmd, in byte[] data);

    /** Bytes to the CAN box (MCU command 0x10). */
    void sendCanData(in byte[] data);

    void registerCallback(ILibreHuCallback callback);
    void unregisterCallback(ILibreHuCallback callback);

    // --- API 2 (new methods go at the end to keep the transaction numbers of older clients) ---

    /** Radio antenna power (GPIO 110 + MCU 0x43), requested by the radio app while it plays. Cut at ACC off. */
    void setRadioAntenna(boolean on);
    boolean isRadioAntennaOn();

    // API 3 to 11: declared only to keep the transaction numbers of API 12 (same order as LibreHU-service's
    // ILibreHuService.aidl, main-beta cb00095); this app calls none of them but getCapabilities. getBluetooth returns ILibreHuBluetooth there: the same
    // binder on the wire, declared as IBinder here so the Bluetooth parcelables are not needed.

    // --- API 3 ---
    IBinder getBluetooth();

    // --- API 4 ---
    Bundle getObdValues();
    int getObdState();
    String getMcuProtocol();

    // --- API 5 ---
    void resetSoc();

    // --- API 6 ---
    void setAudioSource(int source);
    int getAudioSource();

    // --- API 7 ---
    void runKeyAction(String action);

    // --- API 8 ---
    Bundle getObdBattery();
    Bundle getObdCarValues();

    // --- API 9 ---
    int getAndroidInputGain();
    void setAndroidInputGain(int db);
    Bundle getBoardInfo();

    // --- API 10 ---
    Bundle getAudioAdvanced();
    void setAudioAdvanced(in Bundle values);

    // --- API 11 (LibreHU-service main-beta) ---
    Bundle getPlatformInfo();
    /** One entry per capability key ("mcu.link", "sound.processor"...): a Support name, or "<name>:<reason>". */
    Bundle getCapabilities();
    Bundle getCarControls();
    boolean setCarControl(String id, double value);

    // --- API 12 (proposed): audio source claims (FYT 6315 profile, kernel-5.15/specs/librehu-fyt-profile.md §6.2 of
    // the UIS7862 project; number to be agreed with LibreHU-service). Offered when getCapabilities() has
    // "audio.claims" = AVAILABLE or EXPERIMENTAL. Permission org.librehu.permission.AUDIO_SOURCE
    // (signature|privileged). ---
    const int SOURCE_ANDROID = 0;
    const int SOURCE_AUX = 1;
    const int SOURCE_RADIO = 2;
    const int SOURCE_BT_AUDIO = 3;
    const int SOURCE_PHONE = 4;
    const int CLAIM_ERR_BAD_SOURCE = -1;
    const int CLAIM_ERR_HW = -2;
    const int CLAIM_ERR_NOT_POWERED = -3;
    const int CLAIM_ERR_DENIED = -4;
    const int CLAIM_FLAG_START_MUTED = 1;

    /** A claim id > 0, or one of the CLAIM_ERR_* values. The claim ends when token dies. */
    int claimAudioSource(int source, IBinder token, int flags);
    void releaseAudioSource(int claimId);
    void setClaimMuted(int claimId, boolean muted);
}
