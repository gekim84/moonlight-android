package com.limelight.binding.input.touch;

import android.os.Handler;
import android.os.Looper;

import com.limelight.LimeLog;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.nvstream.input.MouseButtonPacket;

public class TrackpadContext implements TouchContext {
    // Cursor inertia: keep the pointer gliding after a fast flick is lifted.
    // Set to true to restore the original glide-after-flick behavior.
    private static final boolean ENABLE_POINTER_FLICK = false;

    // === Tunable from Settings, and live from the in-stream game menu ===
    // Raw slider values (hundredths) so the tuning dialog can show current state.
    public static volatile int tuneMinGain = 40;
    public static volatile int tuneMaxGain = 160;
    public static volatile int tuneSlowSpeed = 4;
    public static volatile int tuneFastSpeed = 260;
    public static volatile int tuneGlideFriction = 97;
    public static volatile int tuneGlideThreshold = 20;
    public static volatile int tuneFlickSmoothing = 50;
    public static volatile int tuneFlickWindow = 100;

    // Derived values actually used by the curve and the scroll glide.
    private static volatile float ACCEL_MIN_GAIN = 0.40f;
    private static volatile float ACCEL_MAX_GAIN = 1.6f;
    private static volatile float ACCEL_SLOW_SPEED = 0.04f;
    private static volatile float ACCEL_FAST_SPEED = 2.6f;
    private static volatile double SCROLL_FLICK_FRICTION = 0.97;
    private static volatile double SCROLL_FLICK_THRESHOLD = 0.2;
    // How strongly each new movement sample counts toward the flick speed estimate.
    // Higher = snappier flicks register; lower = smoother but needs longer swipes.
    private static volatile double FLICK_SMOOTHING = 0.5;

    /** Applies tuning immediately to every active trackpad context. */
    public static void setTuning(int minGain, int maxGain, int slowSpeed, int fastSpeed,
                                 int glideFriction, int glideThreshold,
                                 int flickSmoothing, int flickWindow) {
        tuneMinGain = minGain;
        tuneMaxGain = maxGain;
        tuneSlowSpeed = slowSpeed;
        tuneFastSpeed = fastSpeed;
        tuneGlideFriction = glideFriction;
        tuneGlideThreshold = glideThreshold;
        tuneFlickSmoothing = flickSmoothing;
        tuneFlickWindow = flickWindow;

        ACCEL_MIN_GAIN = minGain / 100f;
        ACCEL_MAX_GAIN = maxGain / 100f;
        ACCEL_SLOW_SPEED = slowSpeed / 100f;
        ACCEL_FAST_SPEED = fastSpeed / 100f;
        SCROLL_FLICK_FRICTION = glideFriction / 100.0;
        SCROLL_FLICK_THRESHOLD = glideThreshold / 100.0;
        FLICK_SMOOTHING = flickSmoothing / 100.0;
        FLICK_VELOCITY_DECAY_TIMEOUT_MS = flickWindow;

        // Guard against an inverted range making the curve misbehave
        if (ACCEL_FAST_SPEED <= ACCEL_SLOW_SPEED) {
            ACCEL_FAST_SPEED = ACCEL_SLOW_SPEED + 0.01f;
        }
    }

    private double accelSmoothedSpeed = 0;

    // Physical trackpad button (push-click) currently held — updated from Game.java.
    // While held, a second finger steers the pointer (click-and-drag) like a real touchpad.
    private static volatile boolean physicalButtonHeld = false;

    // Timestamp (uptimeMillis) of the most recent physical button press, used to
    // suppress the synthetic tap-click machinery for gestures where the user
    // physically clicked — otherwise both fire and produce a double click.
    private static volatile long lastPhysicalButtonPressTime = 0;

    // While the button is held, the first finger that actually moves claims steering.
    // The pressed finger is never perfectly still — its contact centroid drifts as
    // pressure changes — and letting both contribute makes the pointer jump.
    private static volatile int steeringOwner = -1;
    private static final int STEER_CLAIM_THRESHOLD = 3;

    public static void setPhysicalButtonHeld(boolean held) {
        if (!held) {
            steeringOwner = -1;
        }
        physicalButtonHeld = held;
        if (held) {
            lastPhysicalButtonPressTime = android.os.SystemClock.uptimeMillis();
        }
    }

    private void endPinch() {
        if (pinchActive) {
            pinchActive = false;
            pinchAccum = 0;
            conn.sendKeyboardInput((short) 0xA2, KeyboardPacket.KEY_UP, (byte) 0, (byte) 0);
        }
    }

    private boolean hadPhysicalClickThisGesture() {
        return lastPhysicalButtonPressTime >= originalTouchTime;
    }


    private double pendingDeltaX = 0;
    private double pendingDeltaY = 0;
    private int lastTouchX = 0;
    private int lastTouchY = 0;
    private int originalTouchX = 0;
    private int originalTouchY = 0;
    private long originalTouchTime = 0;
    private boolean cancelled;
    private boolean confirmedMove;
    private boolean confirmedDrag;
    private boolean confirmedScroll;
    private double distanceMoved;
    private int pointerCount;
    // Set when the number of fingers changes. Android renumbers pointer indices at
    // that moment, so this context's next event may belong to a different finger —
    // computing a delta across that seam teleports the cursor. Re-anchor instead.
    private boolean needsReanchor = false;
    private boolean clickedMiddle = false;
    private int maxPointerCountInGesture;
    private boolean isClickPending;
    private boolean isDblClickPending;
    private boolean isFlicking;
    private double velocityX = 0.0;
    private double velocityY = 0.0;
    private long lastMoveTime;
    private boolean isScrollTransitioning = false;

    private final NvConnection conn;
    private final int actionIndex;
    private final Handler handler;

    private boolean swapAxis = false;
    private float sensitivityX = 1;
    private float sensitivityY = 1;

    private static final int TAP_MOVEMENT_THRESHOLD = 30;
    private static final int TAP_TIME_THRESHOLD = 230;
    private static final int CLICK_RELEASE_DELAY = TAP_TIME_THRESHOLD;
    // === Pinch to zoom ===
    // Two fingers changing distance is sent as Ctrl + scroll wheel, which Windows
    // apps (browsers, Explorer, Office, image viewers) interpret as zoom.
    // Raw slider values (hundredths). Zoom speed 0 disables pinch entirely.
    public static volatile int tunePinchSpeed = 300;
    public static volatile int tunePinchDominance = 120;
    public static volatile int tunePinchMinDelta = 80;
    public static volatile int tunePinchInvert = 0;

    private static volatile boolean ENABLE_PINCH_ZOOM = true;
    private static volatile double PINCH_SCROLL_PER_PX = 3.0;
    private static volatile double PINCH_MIN_DELTA = 0.8;
    private static volatile double PINCH_DOMINANCE = 1.2;

    /** Applies pinch tuning immediately to every active trackpad context. */
    public static void setPinchInvert(int invert) {
        tunePinchInvert = invert;
    }

    public static void setPinchTuning(int speed, int dominance, int minDelta) {
        tunePinchSpeed = speed;
        tunePinchDominance = dominance;
        tunePinchMinDelta = minDelta;

        PINCH_SCROLL_PER_PX = speed / 100.0;
        PINCH_DOMINANCE = dominance / 100.0;
        PINCH_MIN_DELTA = minDelta / 100.0;
        ENABLE_PINCH_ZOOM = speed > 0;
    }

    // === Scroll axis correction ===
    // One UI 9 also rotates the scroll axes on the Samsung cover keyboard: horizontal
    // finger movement arrives on the vertical wheel axis. These are exposed as 0/1
    // sliders so the right combination can be found live rather than by rebuilding.
    // When the trackpad reports real wheel axes, Android ALSO synthesizes a
    // one-finger swipe for two-finger scrolls. Running both paths double-scrolls in
    // conflicting directions and can engage the synthetic press-and-hold drag.
    // 1 = trust the wheel events only (default), 0 = old behaviour.
    public static volatile int tuneSuppressSynthSwipe = 1;
    // 1 = toast a compact trace of each pointer gesture, for diagnosis.
    public static volatile int tuneDebugTrace = 0;

    public static void setSynthSwipeSuppression(int suppress) {
        tuneSuppressSynthSwipe = suppress;
    }

    public static void setDebugTrace(int on) {
        tuneDebugTrace = on;
    }

    public static volatile int tuneScrollSwapAxes = 1;
    public static volatile int tuneScrollInvertV = 1;
    public static volatile int tuneScrollInvertH = 0;

    public static void setScrollAxisTuning(int swapAxes, int invertV, int invertH) {
        tuneScrollSwapAxes = swapAxes;
        tuneScrollInvertV = invertV;
        tuneScrollInvertH = invertH;
    }

    // === Kinetic glide for wheel-style scrolling ===
    // One UI 9 delivers two-finger scrolling as discrete wheel events, so the
    // finger-lift that used to start a glide is no longer visible. Reconstruct it:
    // track wheel velocity, and when the events stop arriving, keep scrolling with
    // decaying speed. Reuses the existing glide length and sensitivity sliders.
    private static final int WHEEL_GLIDE_START_DELAY_MS = 70;
    private static final int WHEEL_GLIDE_FRAME_MS = 10;

    private static NvConnection wheelConn = null;
    private static double wheelVelV = 0;
    private static double wheelVelH = 0;
    private static long wheelLastTime = 0;
    private static double wheelGlideV = 0;
    private static double wheelGlideH = 0;

    private static final Runnable wheelGlideStep = new Runnable() {
        @Override
        public void run() {
            if (wheelConn == null) {
                return;
            }

            short v = (short) (wheelGlideV * 120);
            short h = (short) (wheelGlideH * 120);
            if (v != 0) {
                wheelConn.sendMouseHighResScroll(v);
            }
            if (h != 0) {
                wheelConn.sendMouseHighResHScroll(h);
            }

            wheelGlideV *= SCROLL_FLICK_FRICTION;
            wheelGlideH *= SCROLL_FLICK_FRICTION;

            if (Math.abs(wheelGlideV * 120) >= 1 || Math.abs(wheelGlideH * 120) >= 1) {
                gestureHandler.postDelayed(this, WHEEL_GLIDE_FRAME_MS);
            }
        }
    };

    private static final Runnable wheelGlideStart = new Runnable() {
        @Override
        public void run() {
            // Per-frame speed at the moment the scroll stopped
            double perFrameV = wheelVelV * WHEEL_GLIDE_FRAME_MS;
            double perFrameH = wheelVelH * WHEEL_GLIDE_FRAME_MS;
            double speed = Math.sqrt(perFrameV * perFrameV + perFrameH * perFrameH);

            if (speed > SCROLL_FLICK_THRESHOLD) {
                wheelGlideV = perFrameV;
                wheelGlideH = perFrameH;
                gestureHandler.post(wheelGlideStep);
            }
        }
    };

    /** Sends a wheel scroll and arms the kinetic glide that follows it. */
    public static void handleWheelScroll(NvConnection conn, float v, float h, long eventTime) {
        wheelConn = conn;

        // A new scroll event cancels any glide in progress
        gestureHandler.removeCallbacks(wheelGlideStart);
        gestureHandler.removeCallbacks(wheelGlideStep);
        wheelGlideV = 0;
        wheelGlideH = 0;

        long dt = (wheelLastTime == 0) ? 16 : Math.max(1, eventTime - wheelLastTime);
        if (dt > 200) {
            // Idle long enough that this is a new gesture, not a continuation
            wheelVelV = 0;
            wheelVelH = 0;
        }
        wheelLastTime = eventTime;

        wheelVelV = wheelVelV * 0.5 + (v / dt) * 0.5;
        wheelVelH = wheelVelH * 0.5 + (h / dt) * 0.5;

        if (v != 0) {
            conn.sendMouseHighResScroll((short) (v * 120));
        }
        if (h != 0) {
            conn.sendMouseHighResHScroll((short) (h * 120));
        }

        // If no further scroll arrives shortly, treat the gesture as finished
        gestureHandler.postDelayed(wheelGlideStart, WHEEL_GLIDE_START_DELAY_MS);
    }

    // === Touchpad pinch gestures ===
    // Android 13+ reports touchpad pinches as CLASSIFICATION_PINCH carrying a scale
    // factor, which survives even when the pad reports as a relative mouse and no
    // per-finger positions are available. Sent to the host as Ctrl + wheel.
    private static final android.os.Handler gestureHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static double gesturePinchAccum = 0;
    private static boolean gesturePinchCtrlDown = false;
    private static NvConnection gesturePinchConn = null;
    private static boolean gesturePinchSeen = false;

    private static final Runnable gesturePinchEnd = new Runnable() {
        @Override
        public void run() {
            if (gesturePinchCtrlDown && gesturePinchConn != null) {
                gesturePinchConn.sendKeyboardInput((short) 0xA2, KeyboardPacket.KEY_UP,
                        (byte) 0, (byte) 0);
            }
            gesturePinchCtrlDown = false;
            gesturePinchAccum = 0;
        }
    };

    /**
     * Handles a pinch gesture reported by the system.
     * Returns true the first time a pinch is seen, so the caller can confirm once
     * that these gestures are actually being delivered on this device.
     */
    public static boolean handleGesturePinch(NvConnection conn, float scaleFactor) {
        if (tunePinchSpeed <= 0 || scaleFactor <= 0) {
            return false;
        }

        gesturePinchConn = conn;
        if (!gesturePinchCtrlDown) {
            gesturePinchCtrlDown = true;
            gesturePinchAccum = 0;
            conn.sendKeyboardInput((short) 0xA2, KeyboardPacket.KEY_DOWN, (byte) 0, (byte) 0);
        }

        // scaleFactor > 1 means the fingers spread, which should zoom in. The correct
        // sign depends on the host's own wheel direction setting, so it gets its own
        // toggle rather than following the scroll inversion.
        double delta = (scaleFactor - 1.0) * tunePinchSpeed;
        if (tunePinchInvert != 0) {
            delta = -delta;
        }
        gesturePinchAccum += delta;

        short ticks = (short) gesturePinchAccum;
        if (ticks != 0) {
            gesturePinchAccum -= ticks;
            conn.sendMouseHighResScroll(ticks);
        }

        // The system does not mark the end of the gesture, so release Ctrl shortly
        // after the pinch events stop arriving.
        gestureHandler.removeCallbacks(gesturePinchEnd);
        gestureHandler.postDelayed(gesturePinchEnd, 120);

        boolean firstEver = !gesturePinchSeen;
        gesturePinchSeen = true;
        return firstEver;
    }

    // === Relative-mouse path ===
    // One UI 9 reclassified the Samsung book-cover-keyboard trackpad from
    // SOURCE_TOUCHPAD to SOURCE_MOUSE_RELATIVE, so its events are consumed in
    // Game.java before any TrackpadContext sees them. That silently disabled the
    // axis remap and the acceleration curve. These events carry pointer deltas
    // only (no per-finger positions), so gesture features cannot be rebuilt here,
    // but the remap and the curve can be — and they share the same tuning values,
    // so the Settings sliders and the in-stream dialog keep working.
    private static double relSmoothedSpeed = 0;
    private static long relLastEventTime = 0;
    private static double relPendingX = 0;
    private static double relPendingY = 0;

    /**
     * Applies the trackpad axis remap and acceleration curve to a raw relative-mouse
     * delta. Returns both components packed into a long: X in the high 32 bits,
     * Y in the low 32 bits.
     */
    public static long applyRelativeTuning(float rawX, float rawY, long eventTime,
                                           boolean swapAxis, float sensX, float sensY) {

        double dx = swapAxis ? rawY : rawX;
        double dy = swapAxis ? rawX : rawY;

        // Reset speed tracking when the pointer has been idle, so a new stroke
        // starts at precision gain instead of inheriting the last one's velocity.
        long dt = (relLastEventTime == 0) ? 8 : Math.max(1, eventTime - relLastEventTime);
        if (dt > 200) {
            relSmoothedSpeed = 0;
            relPendingX = 0;
            relPendingY = 0;
        }
        relLastEventTime = eventTime;

        double instSpeed = Math.sqrt(dx * dx + dy * dy) / dt;
        // Rise slowly (no gain flutter) but fall fast (no lingering high gain after
        // a flick, which would otherwise cause cursor drift on lift-off)
        double alpha = (instSpeed < relSmoothedSpeed) ? 0.65 : 0.3;
        relSmoothedSpeed = relSmoothedSpeed * (1 - alpha) + instSpeed * alpha;

        double t = (relSmoothedSpeed - ACCEL_SLOW_SPEED) / (ACCEL_FAST_SPEED - ACCEL_SLOW_SPEED);
        if (t < 0) t = 0; else if (t > 1) t = 1;
        t = t * t * (3 - 2 * t);
        double gain = ACCEL_MIN_GAIN + (ACCEL_MAX_GAIN - ACCEL_MIN_GAIN) * t;

        // Accumulate fractional movement so slow precise motion is never lost
        relPendingX += dx * sensX * gain;
        relPendingY += dy * sensY * gain;
        short sendX = (short) relPendingX;
        short sendY = (short) relPendingY;
        relPendingX -= sendX;
        relPendingY -= sendY;

        return ((long) sendX << 32) | (sendY & 0xffffffffL);
    }

    private static final int[] fingerX = new int[2];
    private static final int[] fingerY = new int[2];
    private static double lastPinchDist = -1;
    private static boolean pinchActive = false;
    private static double pinchAccum = 0;

    private static final int SCROLL_SPEED_FACTOR_X = 2;
    private static final int SCROLL_SPEED_FACTOR_Y = 3;
    private static final double ACCELERATION_THRESHOLD = 8.0;
    private static final double FLICK_FRICTION = 0.93;
    // Unit: pixels/ms.
    private static final double FLICK_THRESHOLD = 0.8;
    private static final int MOMENTUM_FRAME_INTERVAL_MS = 10;
    private static volatile int FLICK_VELOCITY_DECAY_TIMEOUT_MS = 100;
    private static final int SCROLL_TRANSITION_TIMEOUT_MS = 200;

    public TrackpadContext(NvConnection conn, int actionIndex) {
        this.conn = conn;
        this.actionIndex = actionIndex;
        this.handler = new Handler(Looper.getMainLooper());
    }

    public TrackpadContext(NvConnection conn, int actionIndex, boolean swapAxis, int sensitivityX, int sensitivityY) {
        this(conn, actionIndex);
        this.swapAxis = swapAxis;
        this.sensitivityX = (float) sensitivityX / 100;
        this.sensitivityY = (float) sensitivityY / 100;
    }

    public TrackpadContext(NvConnection conn, int actionIndex,
                           com.limelight.preferences.PreferenceConfiguration prefConfig) {
        this(conn, actionIndex, prefConfig.trackpadSwapAxis,
                prefConfig.trackpadSensitivityX, prefConfig.trackpadSensitivityY);

        // Seed the live tuning from saved preferences.
        setTuning(prefConfig.accelMinGain, prefConfig.accelMaxGain,
                prefConfig.accelSlowSpeed, prefConfig.accelFastSpeed,
                prefConfig.scrollGlideFriction, prefConfig.scrollGlideThreshold,
                prefConfig.flickSmoothing, prefConfig.flickWindow);
        setPinchTuning(prefConfig.pinchSpeed, prefConfig.pinchDominance, prefConfig.pinchMinDelta);
        setScrollAxisTuning(prefConfig.scrollSwapAxes, prefConfig.scrollInvertV,
                prefConfig.scrollInvertH);
        setPinchInvert(prefConfig.pinchInvert);
        setSynthSwipeSuppression(prefConfig.suppressSynthSwipe);
        setDebugTrace(prefConfig.debugTrace);
    }

    private final Runnable scrollTransitionRunnable = new Runnable() {
        @Override
        public void run() {
            isScrollTransitioning = false;
        }
    };

    private final Runnable momentumRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isFlicking) {
                return;
            }

            pendingDeltaX += velocityX * MOMENTUM_FRAME_INTERVAL_MS;
            pendingDeltaY += velocityY * MOMENTUM_FRAME_INTERVAL_MS;

            short intDeltaX = (short) pendingDeltaX;
            short intDeltaY = (short) pendingDeltaY;

            if (intDeltaX != 0 || intDeltaY != 0) {
                conn.sendMouseMove(intDeltaX, intDeltaY);
                pendingDeltaX -= intDeltaX;
                pendingDeltaY -= intDeltaY;
            }

            velocityX *= FLICK_FRICTION;
            velocityY *= FLICK_FRICTION;

            if (Math.sqrt(velocityX * velocityX + velocityY * velocityY) * MOMENTUM_FRAME_INTERVAL_MS < 0.5) {
                isFlicking = false;
                if (confirmedDrag) {
                    conn.sendMouseButtonUp(getMouseButtonIndex());
                    confirmedDrag = false;
                }
            }

            if (isFlicking) {
                handler.postDelayed(this, MOMENTUM_FRAME_INTERVAL_MS);
            }
        }
    };

    private final Runnable scrollMomentumRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isFlicking) {
                return;
            }

            double frameVelocityX = velocityX * MOMENTUM_FRAME_INTERVAL_MS;
            double frameVelocityY = velocityY * MOMENTUM_FRAME_INTERVAL_MS;

            if (Math.abs(frameVelocityX) > Math.abs(frameVelocityY)) {
                conn.sendMouseHighResHScroll((short)(-frameVelocityX * SCROLL_SPEED_FACTOR_X));
                if (Math.abs(frameVelocityY) * 1.05 > Math.abs(frameVelocityX)) {
                    conn.sendMouseHighResScroll((short)(-frameVelocityY * SCROLL_SPEED_FACTOR_Y));
                }
            } else {
                conn.sendMouseHighResScroll((short)(-frameVelocityY * SCROLL_SPEED_FACTOR_Y));
                if (Math.abs(frameVelocityX) * 1.05 >= Math.abs(frameVelocityY)) {
                    conn.sendMouseHighResHScroll((short)(-frameVelocityX * SCROLL_SPEED_FACTOR_X));
                }
            }

            velocityX *= SCROLL_FLICK_FRICTION;
            velocityY *= SCROLL_FLICK_FRICTION;

            if (Math.sqrt(velocityX * velocityX + velocityY * velocityY) * MOMENTUM_FRAME_INTERVAL_MS < 0.5) {
                isFlicking = false;
            }

            if (isFlicking) {
                handler.postDelayed(this, MOMENTUM_FRAME_INTERVAL_MS);
            }
        }
    };

    @Override
    public int getActionIndex() {
        return actionIndex;
    }

    private boolean isWithinTapBounds(int touchX, int touchY) {
        int xDelta = Math.abs(touchX - originalTouchX);
        int yDelta = Math.abs(touchY - originalTouchY);
        return xDelta <= TAP_MOVEMENT_THRESHOLD && yDelta <= TAP_MOVEMENT_THRESHOLD;
    }

    private boolean isTap(long eventTime) {
        if (confirmedDrag || confirmedMove || confirmedScroll) {
            return false;
        }

        if (actionIndex + 1 != maxPointerCountInGesture) {
            return false;
        }

        long timeDelta = eventTime - originalTouchTime;
        return isWithinTapBounds(lastTouchX, lastTouchY) && timeDelta <= TAP_TIME_THRESHOLD;
    }

    private byte getMouseButtonIndex() {
        if (pointerCount == 2) {
            return MouseButtonPacket.BUTTON_RIGHT;
        } else if (pointerCount == 3) {
            clickedMiddle = true;
            return MouseButtonPacket.BUTTON_MIDDLE;
        } else {
            return MouseButtonPacket.BUTTON_LEFT;
        }
    }

    @Override
    public boolean touchDownEvent(int eventX, int eventY, long eventTime, boolean isNewFinger) {
        if (isFlicking) {
            isFlicking = false;
            handler.removeCallbacksAndMessages(null);
        }

        if (actionIndex < 2) {
            fingerX[actionIndex] = eventX;
            fingerY[actionIndex] = eventY;
        }
        originalTouchX = lastTouchX = eventX;
        originalTouchY = lastTouchY = eventY;

        pendingDeltaX = pendingDeltaY = 0;

        if (isNewFinger) {
            // A completely new gesture has started.
            // Cancel any pending scroll->move transition.
            clickedMiddle = false;
            handler.removeCallbacks(scrollTransitionRunnable);
            isScrollTransitioning = false;
            maxPointerCountInGesture = pointerCount;
            originalTouchTime = eventTime;
            cancelled = confirmedMove = confirmedScroll = false;
            distanceMoved = 0;
            velocityX = 0;
            velocityY = 0;
            lastMoveTime = eventTime;
            if (isClickPending && !(android.os.SystemClock.uptimeMillis() - lastPhysicalButtonPressTime < CLICK_RELEASE_DELAY)) {
                isClickPending = false;
                isDblClickPending = true;
                confirmedDrag = true;
            }
        } else {
            if (pointerCount == 2 && !confirmedMove) {
                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_MIDDLE);
                conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_MIDDLE);
                isClickPending = false;
                isDblClickPending = false;
                confirmedDrag = false;
                clickedMiddle = true;
            // Second finger released, should trigger right click immediately
            } else if (pointerCount == 1 && !confirmedMove && !clickedMiddle) {
                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                isClickPending = false;
                isDblClickPending = false;
                confirmedDrag = false;
            }
        }

        if (actionIndex < 2) {
            fingerX[actionIndex] = eventX;
            fingerY[actionIndex] = eventY;
        }
        originalTouchX = lastTouchX = eventX;
        originalTouchY = lastTouchY = eventY;

        pendingDeltaX = pendingDeltaY = 0;

        return true;
    }

    @Override
    public void touchUpEvent(int eventX, int eventY, long eventTime) {
        if (cancelled) {
            return;
        }

        // Decay velocity based on time since last move event to avoid
        // flicks when the user pauses before lifting their finger.
        long timeSinceLastMove = eventTime - lastMoveTime;
        if (timeSinceLastMove > 0) {
            double decay = Math.max(0.0, 1.0 - (double)timeSinceLastMove / FLICK_VELOCITY_DECAY_TIMEOUT_MS);
            velocityX *= decay;
            velocityY *= decay;
        }

        byte buttonIndex = getMouseButtonIndex();

        if (isDblClickPending) {
            handler.removeCallbacksAndMessages(null);
            conn.sendMouseButtonUp(buttonIndex);
            conn.sendMouseButtonDown(buttonIndex);
            conn.sendMouseButtonUp(buttonIndex);
            isClickPending = false;
            confirmedDrag = false;
        }
        else if (confirmedDrag) {
            handler.removeCallbacksAndMessages(null);

            double speed = Math.sqrt(velocityX * velocityX + velocityY * velocityY);
            if (speed > FLICK_THRESHOLD) {
                isFlicking = true;
                handler.post(momentumRunnable);
            } else {
                conn.sendMouseButtonUp(buttonIndex);
                confirmedDrag = false;
            }
        }
        else if (isTap(eventTime) && !hadPhysicalClickThisGesture()) {
            // (A physical push-click already sent its own click; sending a synthetic
            // one too would double-click, and would arm the double-tap-drag path.)
            conn.sendMouseButtonDown(buttonIndex);
            isClickPending = true;

            handler.removeCallbacksAndMessages(null);
            handler.postDelayed(() -> {
                if (isClickPending) {
                    conn.sendMouseButtonUp(buttonIndex);
                    isClickPending = false;
                }
                isDblClickPending = false;
            }, CLICK_RELEASE_DELAY);
        }
        else if (confirmedMove) {
            // This was a move/scroll that wasn't a drag or tap. Let's see if we should flick.
            double speed = Math.sqrt(velocityX * velocityX + velocityY * velocityY);
            if (confirmedScroll) {
                if (speed > SCROLL_FLICK_THRESHOLD) {
                    isFlicking = true;
                    handler.post(scrollMomentumRunnable);
                }
            } else if (speed > FLICK_THRESHOLD) {
                // A 1-finger move can flick. A >1 finger move that wasn't a scroll shouldn't cause a mouse move flick.
                if (ENABLE_POINTER_FLICK && maxPointerCountInGesture == 1) {
                    isFlicking = true;
                    handler.post(momentumRunnable);
                }
            }
        }
    }

    @Override
    public boolean touchMoveEvent(int eventX, int eventY, long eventTime) {
        if (cancelled) {
            return true;
        }

        if (actionIndex < 2) {
            fingerX[actionIndex] = eventX;
            fingerY[actionIndex] = eventY;
        }

        if (needsReanchor) {
            // First event after a finger count change: adopt this position as the new
            // origin and emit nothing, so a renumbered finger can't jump the cursor.
            needsReanchor = false;
            lastTouchX = eventX;
            lastTouchY = eventY;
            lastMoveTime = eventTime;
            accelSmoothedSpeed = 0;
            velocityX = 0;
            velocityY = 0;
            return true;
        }

        if (eventX != lastTouchX || eventY != lastTouchY) {
            long deltaTime = eventTime - lastMoveTime;

            checkForConfirmedMove(eventX, eventY);

            if (isDblClickPending) {
                isDblClickPending = false;
                confirmedDrag = true;
            }

            int rawDeltaX = eventX - lastTouchX;
            int rawDeltaY = eventY - lastTouchY;
            int absDeltaX, absDeltaY;

            double magnitude = Math.sqrt(rawDeltaX * rawDeltaX + rawDeltaY * rawDeltaY);
            // --- Touchpad-style acceleration curve (replaces the fixed cbrt curve) ---
            if (deltaTime > 200 || deltaTime <= 0) {
                // New gesture or stalled finger: reset speed tracking
                accelSmoothedSpeed = 0;
            }
            double instSpeed = magnitude / Math.max(1, deltaTime);
            // Rise slowly (no gain flutter) but fall fast (no lingering high gain
            // after a flick, which would otherwise cause cursor drift on lift-off)
            double accelAlpha = (instSpeed < accelSmoothedSpeed) ? 0.65 : 0.3;
            accelSmoothedSpeed = accelSmoothedSpeed * (1 - accelAlpha) + instSpeed * accelAlpha;

            double accelT = (accelSmoothedSpeed - ACCEL_SLOW_SPEED) / (ACCEL_FAST_SPEED - ACCEL_SLOW_SPEED);
            if (accelT < 0) accelT = 0; else if (accelT > 1) accelT = 1;
            accelT = accelT * accelT * (3 - 2 * accelT);
            double precisionMultiplier = ACCEL_MIN_GAIN + (ACCEL_MAX_GAIN - ACCEL_MIN_GAIN) * accelT;

            float deltaX, deltaY;
            if (swapAxis) {
                deltaY = rawDeltaX;
                deltaX = rawDeltaY;

                absDeltaX = Math.abs(rawDeltaY);
                absDeltaY = Math.abs(rawDeltaX);
            } else {
                deltaX = rawDeltaX;
                deltaY = rawDeltaY;

                absDeltaX = Math.abs(rawDeltaX);
                absDeltaY = Math.abs(rawDeltaY);
            }

            deltaX *= precisionMultiplier;
            deltaY *= precisionMultiplier;

            deltaX *= sensitivityX;
            deltaY *= sensitivityY;

            // Update velocity for flicking
            if (deltaTime > 0 && (confirmedMove || confirmedDrag)) {
                double currentVelocityX = deltaX / deltaTime;
                double currentVelocityY = deltaY / deltaTime;

                if (velocityX == 0 && velocityY == 0) {
                    // First measurement
                    velocityX = currentVelocityX;
                    velocityY = currentVelocityY;
                } else {
                    // Simple EMA for smoothing
                    velocityX = velocityX * (1 - FLICK_SMOOTHING) + currentVelocityX * FLICK_SMOOTHING;
                    velocityY = velocityY * (1 - FLICK_SMOOTHING) + currentVelocityY * FLICK_SMOOTHING;
                }
            }

            lastMoveTime = eventTime;

            pendingDeltaX += deltaX;
            pendingDeltaY += deltaY;

            lastTouchX = eventX;
            lastTouchY = eventY;

            short sendDeltaX = (short)pendingDeltaX;
            short sendDeltaY = (short)pendingDeltaY;

            if (pointerCount == 1) {
                // Don't move the mouse immediately after a scroll
                if (!isScrollTransitioning) {
                    if (sendDeltaX != 0 || sendDeltaY != 0) {
                        conn.sendMouseMove(sendDeltaX, sendDeltaY);
                    }
                }
            } else if (physicalButtonHeld) {
                if (steeringOwner == -1) {
                    if (Math.abs(sendDeltaX) >= STEER_CLAIM_THRESHOLD
                            || Math.abs(sendDeltaY) >= STEER_CLAIM_THRESHOLD) {
                        steeringOwner = actionIndex;
                    }
                }
                if (steeringOwner != -1 && steeringOwner != actionIndex) {
                    // Not the steering finger — ignore its drift entirely.
                    return true;
                }
                // While the physical button is held, EITHER finger may steer. Which
                // finger gets index 0 vs 1 depends on touch order, and the roles can
                // swap when a finger lifts and re-lands, so keying steering to index 1
                // alone would silently drop movement in those cases. The pressed finger
                // is normally stationary, so it contributes no deltas.
                if (sendDeltaX != 0 || sendDeltaY != 0) {
                    conn.sendMouseMove(sendDeltaX, sendDeltaY);
                }
            } else {
                if (actionIndex == 1) {
                    if (confirmedDrag) {
                        if (sendDeltaX != 0 || sendDeltaY != 0) {
                            conn.sendMouseMove(sendDeltaX, sendDeltaY);
                        }
                    } else if (pointerCount == 2) {
                        checkForConfirmedScroll();

                        boolean pinching = false;
                        if (ENABLE_PINCH_ZOOM && confirmedScroll) {
                            double dx = fingerX[0] - fingerX[1];
                            double dy = fingerY[0] - fingerY[1];
                            double dist = Math.sqrt(dx * dx + dy * dy);
                            if (lastPinchDist >= 0) {
                                double dDist = dist - lastPinchDist;
                                double travel = Math.max(Math.abs(sendDeltaX), Math.abs(sendDeltaY));
                                if (Math.abs(dDist) >= PINCH_MIN_DELTA
                                        && Math.abs(dDist) > travel * PINCH_DOMINANCE) {
                                    pinching = true;
                                    if (!pinchActive) {
                                        pinchActive = true;
                                        pinchAccum = 0;
                                        conn.sendKeyboardInput((short) 0xA2, KeyboardPacket.KEY_DOWN,
                                                (byte) 0, (byte) 0);
                                    }
                                    // Negated: fingers spreading (positive dDist) must zoom IN,
                                    // which on Windows is a positive Ctrl+wheel tick.
                                    pinchAccum += -dDist * PINCH_SCROLL_PER_PX;
                                    short ticks = (short) pinchAccum;
                                    if (ticks != 0) {
                                        pinchAccum -= ticks;
                                        conn.sendMouseHighResScroll(ticks);
                                    }
                                }
                            }
                            lastPinchDist = dist;
                        }

                        if (!pinching && pinchActive) {
                            endPinch();
                        }

                        if (confirmedScroll && !pinching) {
                            if (absDeltaX > absDeltaY) {
                                conn.sendMouseHighResHScroll((short)(-sendDeltaX * SCROLL_SPEED_FACTOR_X));
                                if (absDeltaY * 1.05 > absDeltaX) {
                                    conn.sendMouseHighResScroll((short)(-sendDeltaY * SCROLL_SPEED_FACTOR_Y));
                                }
                            } else {
                                conn.sendMouseHighResScroll((short)(-sendDeltaY * SCROLL_SPEED_FACTOR_Y));
                                if (absDeltaX * 1.05 >= absDeltaY) {
                                    conn.sendMouseHighResHScroll((short)(-sendDeltaX * SCROLL_SPEED_FACTOR_X));
                                }
                            }
                        }
                    }
                }
            }

            pendingDeltaX -= sendDeltaX;
            pendingDeltaY -= sendDeltaY;
        }

        return true;
    }

    @Override
    public void cancelTouch() {
        cancelled = true;

        if (isFlicking) {
            isFlicking = false;
            handler.removeCallbacksAndMessages(null);
        }

        if (confirmedDrag) {
            conn.sendMouseButtonUp(getMouseButtonIndex());
        }
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setPointerCount(int pointerCount) {
        if (this.pointerCount == 2 && pointerCount == 1) {
            // We just finished a 2-finger scroll.
            // Block mouse movement for a short period to avoid stray movement
            // from the remaining finger before it's lifted.
            isScrollTransitioning = true;
            handler.postDelayed(scrollTransitionRunnable, SCROLL_TRANSITION_TIMEOUT_MS);
        } else if (this.pointerCount == 1 && pointerCount == 2) {
            // User put a second finger down. If we were in a scroll transition, cancel it.
            handler.removeCallbacks(scrollTransitionRunnable);
            isScrollTransitioning = false;
        }

        if (pointerCount < this.pointerCount && confirmedDrag && !isFlicking) {
            conn.sendMouseButtonUp(getMouseButtonIndex());
            confirmedDrag = false;
            confirmedMove = false;
            confirmedScroll = false;
            isClickPending = false;
            isDblClickPending = false;
        }

        if (this.pointerCount != pointerCount) {
            needsReanchor = true;
            lastPinchDist = -1;
            endPinch();
        }
        this.pointerCount = pointerCount;

        if (pointerCount > maxPointerCountInGesture) {
            maxPointerCountInGesture = pointerCount;
        }
    }

    private void checkForConfirmedMove(int eventX, int eventY) {
        // If we've already confirmed something, get out now
        if (confirmedMove || confirmedDrag) {
            return;
        }

        // If it leaves the tap bounds before the drag time expires, it's a move.
        if (!isWithinTapBounds(eventX, eventY)) {
            confirmedMove = true;
            return;
        }

        // Check if we've exceeded the maximum distance moved
        distanceMoved += Math.sqrt(Math.pow(eventX - lastTouchX, 2) + Math.pow(eventY - lastTouchY, 2));
        if (distanceMoved >= TAP_MOVEMENT_THRESHOLD) {
            confirmedMove = true;
        }
    }

    private void checkForConfirmedScroll() {
        confirmedScroll = (actionIndex == 1 && pointerCount == 2 && confirmedMove);
    }
}
