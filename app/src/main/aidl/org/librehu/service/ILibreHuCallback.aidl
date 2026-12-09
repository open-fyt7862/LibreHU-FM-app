package org.librehu.service;

oneway interface ILibreHuCallback {
    void onVehicleFlags(int flags);
    void onAudioChanged();
    /** Every MCU frame, both directions (fromMcu = false for frames sent by the service). */
    void onMcuFrame(int cmd, in byte[] data, boolean fromMcu);
    /** Steering wheel / front panel key: channel 5-6 wheel, 3-4 front panel, 2 knob; values = ADC readings. */
    void onKey(int channel, in int[] values, boolean released, boolean learning);
    void onCanData(in byte[] data);

    // --- API 12, proposed with the claims (appended: an older service never calls it) ---
    const int REASON_GRANTED = 0;
    const int REASON_PREEMPTED = 1;
    const int REASON_FOCUS_LOST = 2;
    const int REASON_SUSPENDED = 3;
    const int REASON_RESUMED = 4;
    const int REASON_OVERLAY_START = 5;
    const int REASON_OVERLAY_END = 6;
    const int REASON_RELEASED = 7;
    const int REASON_HW_ERROR = 8;
    const int REASON_TRANSIENT_MUTE = 9;
    const int REASON_TRANSIENT_UNMUTE = 10;

    void onAudioSourceChanged(int source, int claimId, int reason);
}
