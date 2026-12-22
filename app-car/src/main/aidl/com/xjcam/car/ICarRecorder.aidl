package com.xjcam.car;

import android.view.Surface;

interface ICarRecorder {
    void startPreview(in Surface surface, int width, int height);
    void stopPreview();
    void stopRecording();
    void requestPairingQr();
}
