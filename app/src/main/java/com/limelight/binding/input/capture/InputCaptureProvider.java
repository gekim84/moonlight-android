package com.limelight.binding.input.capture;

import android.view.MotionEvent;

public abstract class InputCaptureProvider {
    protected boolean isCapturing;
    protected boolean isCursorVisible;

    public void enableCapture() {
        isCapturing = true;
        hideCursor();
    }
    public void disableCapture() {
        isCapturing = false;
        showCursor();
    }

    public void destroy() {}

    public boolean isCapturingEnabled() {
        return isCapturing;
    }

    public boolean isCapturingActive() {
        return isCapturing;
    }

    public void showCursor() {
        isCursorVisible = true;
    }

    public void hideCursor() {
        isCursorVisible = false;
    }

    /**
     * Hides the local pointer icon without requesting pointer capture.
     *
     * hideCursor() couples the two, and capturing the pointer stops Android
     * classifying touchpad gestures, which disables pinch to zoom. This lets the
     * Android arrow be hidden while those gestures keep arriving.
     */
    public void hideCursorIconOnly() {}

    public boolean eventHasRelativeMouseAxes(MotionEvent event) {
        return false;
    }

    public float getRelativeAxisX(MotionEvent event, int pointerIndex) {
        return 0;
    }

    public float getRelativeAxisX(MotionEvent event) {
        return getRelativeAxisX(event, 0);
    }

    public float getRelativeAxisY(MotionEvent event, int pointerIndex) {
        return 0;
    }

    public float getRelativeAxisY(MotionEvent event) {
        return getRelativeAxisY(event, 0);
    }

    public void onWindowFocusChanged(boolean focusActive) {}
}
