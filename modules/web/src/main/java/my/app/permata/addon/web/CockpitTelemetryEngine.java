package my.app.permata.addon.web;
// [PERMATA_VER] CTE-v4.6 | 2026-12-23 | Finalize active driving trip immediately on car disconnect NUCLEAR_TEARDOWN (and push updated state to Car Widget) instead of waiting for next app open

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import my.app.permata.auto.PermataCarWidgetProvider;
import my.app.utils.log.Log;

/**
 * App-scoped native 1 Hz GPS telemetry & 3-stage automotive trip logger for
 * Permata Auto (Option #3 Hybrid Architecture).
 *
 * Runs continuously while Permata Auto is active — across Cockpit Homepage,
 * external Web Browser pages (Douyin/TikTok), YouTube, IPTV, Favorites,
 * Folders, Playlists, and Settings — so GPS fixes and Trip Logs are never lost
 * when the Cockpit WebView is hidden or killed under memory pressure.
 */
@Keep
public final class CockpitTelemetryEngine {
	public static final String MODULE_VER = "CTE-v4.6";
	private static final String PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_STATE_JSON = "state_json";
	private static final String KEY_NATIVE_ACTIVE_TRIP = "native_active_trip_json";
	private static final String KEY_NATIVE_COMPLETED_TRIPS = "native_completed_trips_json";
	private static final String KEY_IMU_ENABLED = "imu_fusion_enabled";
	private static final String KEY_IMU_YAW_RAD = "imu_mount_yaw_rad";
	private static final String KEY_IMU_YAW_LOCKED = "imu_mount_yaw_locked";

	private static final long GPS_UPDATE_INTERVAL_MS = 500L;
	private static final long FAST_PUSH_INTERVAL_MS = 50L; // 20 Hz silky-smooth linear push
	private static final float GPS_MIN_DISTANCE_M = 0f;
	private static final long GPS_STALE_MS = 5_000L;
	private static final long TRIP_RESUME_PHONE_MAX_GAP_MS = 45_000L;
	private static final long TRIP_RESUME_CAR_MIN_GAP_MS = 120_000L;
	private static final long TRIP_RESUME_CAR_MAX_GAP_MS = 300_000L;
	private static final long TRIP_RESUME_LOW_SPEED_CAR_GAP_MS = 90_000L;
	private static final long TRIP_RESUME_LOW_SPEED_PHONE_GAP_MS = 10_000L;
	private static final long GEOCODE_MIN_INTERVAL_MS = 60_000L;
	private static final float GEOCODE_MIN_DISTANCE_M = 3_000f;
	private static final int MAX_COMPLETED_QUEUE = 30;
	private static final int MAX_STORED_POINTS = 36;
	private static final int MAX_RING_SAMPLES = 40;
	private static final long RING_WINDOW_MS = 35_000L;

	private static final ExecutorService GEOCODE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "PermataCockpitGeocode");
		t.setDaemon(true);
		return t;
	});

	private static volatile CockpitTelemetryEngine INSTANCE;

	public interface TelemetryListener {
		void onTelemetryUpdated(@NonNull String telemetryJson, boolean hasCompletedQueue);
		void onFastSensorFrame(@NonNull String fastSensorArgs);
	}

	private static final class FixSample {
		final double lat;
		final double lon;
		final double speedKmh;
		final String place;
		final long tsMs;

		FixSample(double lat, double lon, double speedKmh, String place, long tsMs) {
			this.lat = lat;
			this.lon = lon;
			this.speedKmh = speedKmh;
			this.place = (place != null) ? place : "";
			this.tsMs = tsMs;
		}
	}

	private final Context appCtx;
	private final SharedPreferences prefs;
	private final HandlerThread sensorThread;
	private final Handler sensorHandler;

	private final Object lock = new Object();
	private final Set<Integer> activeActivityTokens = new HashSet<>();
	private final Set<Integer> carActivityTokens = new HashSet<>();
	private volatile boolean carMode;
	private boolean cachedHasCompletedTrips;
	private final double[] scratchBasis = new double[6];
	private final StringBuilder fastArgsSb = new StringBuilder(160);
	private volatile boolean locationUpdatesActive;
	private boolean bootRecovered;

	private static final class ListenerEntry {
		final WeakReference<TelemetryListener> ref;
		boolean visible;
		boolean carMode;

		ListenerEntry(@NonNull TelemetryListener listener, boolean carMode) {
			this.ref = new WeakReference<>(listener);
			this.carMode = carMode;
		}
	}

	private final List<ListenerEntry> listenerEntries = new ArrayList<>(4);
	private volatile boolean cockpitVisible;

	// Latest GPS & Geocoding state
	@Nullable
	private Location lastLocation;
	@Nullable
	private Location lastGeocodedLocation;
	private long lastGeocodeAttemptMs;
	@Nullable
	private volatile String cachedPlaceName;
	@Nullable
	private volatile String cachedCountryCode;
	private long lastFixWallMs;
	private double lastLat = 5.2949;
	private double lastLon = 100.2593;
	private double lastAltM = 18.0;
	private double lastHeading = 292.0;
	private double liveHeading = 292.0;
	private int headingSrcCode = 0; // 0=GPS, 1=IMU Compass
	private double lastSpeedKmh = 0.0;
	private double liveSpeedKmh = 0.0;
	private float lastAccuracy = 999f;
	private boolean gpsLive;

	// =========================================================================
	// v3.9.0 Hardware Sensor Fusion (Linear Accel + Gyro/Rotation + Barometer)
	// =========================================================================
	private boolean sensorsRegistered;
	private boolean sensorsRegisteredForVisible;
	private int currentSensorDelay = -1;
	private int currentSensorLatencyUs = -1;
	private volatile long currentWatchdogMs = 1000L;
	private volatile boolean imuEnabled = true;
	private boolean hasHwLinAcc;
	private boolean hasHwGyro;
	private boolean hasHwGameRot;
	private boolean hasHwCompassRot;
	private boolean hasBarometer;

	// v3.9.7: Startup Static-Dwell 3D Orientation Capture + Micro-Shift Detector + Dynamic-G Decoupling
	//         + Straight-Cruise Level Observer + Wahba 2D Procrustes + Baro Drift Auto-Zero
	private final float[] gyroBias = new float[]{0f, 0f, 0f};
	private long lastGyroNs = 0L;
	private long lastLinAccNs = 0L;
	private double yawRateRadSec = 0.0;
	private double pitchRateDegSec = 0.0;
	private double rollRateDegSec = 0.0;
	private double latestGyroMagRadSec = 0.0;
	private double latestLinAccMagMs2 = 0.0;
	private double biasLonG = 0.0;
	private double biasLatG = 0.0;
	private double fusedHeadingDeg = 292.0;
	private boolean hasFusedHeading = false;
	private double magCabinOffsetDeg = 0.0;
	private boolean hasMagCabinOffset = false;

	// Startup Static-Dwell Orientation Auto-Zeroing (prevents tilted phone mount from causing permanent roll!)
	private boolean mountStaticLocked = false;
	private long staticDwellStartMs = 0L;
	private double staticUpSumX = 0.0;
	private double staticUpSumY = 0.0;
	private double staticUpSumZ = 0.0;
	private int staticUpSamples = 0;
	private final float[] staticRefUp = new float[]{0f, 0f, 1f};
	private boolean hasStaticRefUp = false;

	// Micro-Shift / Mount-Slip Detector (1.5 deg .. 11.5 deg nudge re-zeroing)
	private boolean microShiftPending = false;
	private long microShiftStartMs = 0L;
	private double microShiftSumX = 0.0;
	private double microShiftSumY = 0.0;
	private double microShiftSumZ = 0.0;
	private int microShiftSamples = 0;
	private long lastSteadyCruiseNs = 0L;

	// v3.9.9: Shock-Resilient Sustained Re-Mount & Road-Jolt Immunity State
	private long remountExceedStartMs = 0L;
	private long gyroDisturbStartMs = 0L;
	private long lastRoadShockMs = 0L;
	private double latestVertShockMs2 = 0.0;

	// v3.9.8: Live User-Configurable Auto-Zero & GPS+IMU Fusion Parameters (auto-synced from state_json)
	private volatile boolean gpsFusionEnabled = true;
	private volatile long cfgStartupDwellMs = 1500L;
	private volatile long cfgMicroShiftMs = 2000L;
	private volatile double cfgCruiseRollTauSec = 9.0;
	private volatile double cfgCruisePitchTauSec = 14.0;
	private volatile double cfgCruiseGBiasTauSec = 10.0;

	// v3.9.10: Power & Telemetry Profile + Adaptive Parked Throttling + Deadband IPC
	private volatile int powerProfileCode = 1; // 0=PERFORMANCE, 1=BALANCED, 2=SAVER
	private volatile double cfgTripDwellSec = 300.0; // 180s / 300s / 600s
	private long currentGpsIntervalMs = GPS_UPDATE_INTERVAL_MS;
	private long parkedIdleSinceMs = 0L;
	private double lastPushedSpeed = -999.0;
	private double lastPushedHeading = -999.0;
	private double lastPushedPitch = -999.0;
	private double lastPushedRoll = -999.0;
	private double lastPushedLonG = -999.0;
	private double lastPushedLatG = -999.0;

	// v3.9.8: Tightly-Coupled GPS-Aided INS Ground-Truth Telemetry State
	private double latestGpsLonG = 0.0;
	private double latestGpsLatG = 0.0;
	private double latestGpsYawRateRadSec = 0.0;
	private double latestGpsGradeDeg = 0.0;
	private double latestGpsClimbMpm = 0.0;
	private long lastGpsKinMs = 0L;
	private double smoothGpsAltM = 18.0;
	private boolean hasSmoothGpsAlt = false;
	private double gradeRefAltM = 18.0;
	private double gradeRefLat = 0.0;
	private double gradeRefLon = 0.0;
	private long gradeRefMs = 0L;
	private boolean hasGradeRef = false;

	// v3.9.6: 2D Kinematic Kalman & Anti-Teleport Trip Filter
	private boolean hasKalmanPos = false;
	private double kfLat = 5.2949;
	private double kfLon = 100.2593;
	private double kfVelLat = 0.0;
	private double kfVelLon = 0.0;
	private double kfVarM2 = 400.0;
	private boolean hasPendingJump = false;
	private double pendingJumpLat = 0.0;
	private double pendingJumpLon = 0.0;
	private long pendingJumpMs = 0L;
	private double lastAcceptedStepBearing = -1.0;

	private final float[] rotMatGame = new float[9];
	private final float[] rotMatWorld = new float[9];
	private final float[] orientAngles = new float[3];
	private final float[] gravEst = new float[]{0f, 0f, 9.81f};
	private final float[] upPhone = new float[]{0f, 0f, 1f};
	private final float[] mountUpPhone = new float[]{0f, 0f, 1f};
	private final float[] zeroUpPhone = new float[]{0f, 0f, 1f};
	private boolean hasUpPhone;
	private boolean hasMountUp;
	private boolean hasZeroUp;

	private double mountYawRad = 0.0;
	private boolean mountYawLocked;
	private double yawSinSum = 0.0;
	private double yawCosSum = 0.0;
	private int yawAlignSamples = 0;

	private boolean phoneDisturbed;
	private long disturbedUntilMs = 0L;
	private long stableSinceMs = 0L;
	private int imuModeCode = 0; // 0=GPS, 1=ALIGN, 2=IMU

	private double curLatG = 0.0;
	private double curLonG = 0.0;
	private double curTotalG = 0.0;
	private double rawHorizFwd0 = 0.0;
	private double rawHorizRight0 = 0.0;
	private double curPitchDeg = 0.0;
	private double curRollDeg = 0.0;
	private double curRoughness = 0.0;
	private double vertRmsSq = 0.0;

	private double baroHpa = 0.0;
	private double baroAltOffsetM = 0.0;
	private boolean hasBaroOffset;
	private double baroLiveAltM = 18.0;
	private double lastClimbAltM = 18.0;
	private long lastClimbSampleMs = 0L;
	private double climbRateMpm = 0.0;

	private double hwCompassDeg = 292.0;
	private boolean hasHwCompassVal;

	private int harshBrakeCount = 0;
	private int hardAccelCount = 0;
	private long lastHarshBrakeMs = 0L;
	private long lastHardAccelMs = 0L;

	// 0-60 / 0-100 km/h Auto Performance Launch Timer
	private int perfStateCode = 0; // 0=READY, 1=ARMED, 2=RUN, 3=DONE
	private long perfStartMs = 0L;
	private double perf060Sec = 0.0;
	private double perf0100Sec = 0.0;
	private double perfBest0100Sec = 0.0;
	private double perfElapsedSec = 0.0;

	private long lastFastPushMs = 0L;
	private boolean fastPushDirty = false;

	// 3-Stage Automotive Telematics Trip State
	private String tripState = "idle"; // "idle" | "arming" | "driving"
	private String activeTripId = "";
	private double tripKm;
	private double maxKmh;
	private double tripSec;
	private double tripIdleSec;
	private boolean tripJamDwell;
	private int tripJamCount;
	private boolean tripParkedFlushed;
	private long lastCheckpointMs;
	private double lastCheckpointKm;

	private double smoothSpeedKmh;
	private double prevGSpeedKmh;
	private double prevGHeading;
	private double peakG;
	private double ecoScore = 94.0;

	private boolean hasLastTripCoord;
	private double lastTripLat;
	private double lastTripLon;

	private boolean hasStationaryCoord;
	private double lastStationaryLat;
	private double lastStationaryLon;
	private String lastStationaryPlace = "";

	private boolean hasArmStart;
	private double armStartLat;
	private double armStartLon;
	private String armStartPlace = "";
	private double armKm;
	private double armSec;
	private double armLowSpeedSec;
	private final List<double[]> armPoints = new ArrayList<>();

	private boolean hasTripStart;
	private double tripStartLat;
	private double tripStartLon;
	private String tripStartPlace = "";
	private final List<double[]> tripPoints = new ArrayList<>();

	private boolean hasDwellAnchor;
	private double dwellAnchorLat;
	private double dwellAnchorLon;
	private long dwellStartMs;

	private final ArrayDeque<FixSample> preTripRing = new ArrayDeque<>();

	private final LocationListener locationListener = new LocationListener() {
		@Override
		public void onLocationChanged(@NonNull Location location) {
			handleLocationFix(location, false);
		}

		@Override
		public void onProviderEnabled(@NonNull String provider) {
		}

		@Override
		public void onProviderDisabled(@NonNull String provider) {
		}

		@Deprecated
		@Override
		public void onStatusChanged(String provider, int status, Bundle extras) {
		}
	};

	private final Runnable dwellWatchdog = new Runnable() {
		@Override
		public void run() {
			onOneSecondTick();
			if (locationUpdatesActive) {
				long nextMs = computeWatchdogIntervalMs();
				currentWatchdogMs = nextMs;
				sensorHandler.postDelayed(this, nextMs);
			}
		}
	};

	private long computeWatchdogIntervalMs() {
		if (cockpitVisible) return 1000L;
		long nowMs = System.currentTimeMillis();
		synchronized (lock) {
			boolean parkedQuiet = (liveSpeedKmh < 1.5) && "idle".equals(tripState)
					&& parkedIdleSinceMs > 0L && (nowMs - parkedIdleSinceMs) >= 15_000L;
			return parkedQuiet ? 5000L : 1000L;
		}
	}

	private final Runnable fastPushLoop = new Runnable() {
		@Override
		public void run() {
			if (!cockpitVisible) return;
			boolean pushNow;
			long nextDelayMs;
			long nowMs = System.currentTimeMillis();
			synchronized (lock) {
				boolean parkedQuiet = (liveSpeedKmh < 1.5) && "idle".equals(tripState)
						&& parkedIdleSinceMs > 0L && (nowMs - parkedIdleSinceMs) >= 10_000L;
				if (powerProfileCode == 0) {
					nextDelayMs = FAST_PUSH_INTERVAL_MS; // 20 Hz always
				} else if (powerProfileCode == 2) {
					nextDelayMs = parkedQuiet ? 500L : 100L; // 10 Hz driving, 2 Hz parked
				} else {
					nextDelayMs = parkedQuiet ? 250L : FAST_PUSH_INTERVAL_MS; // 20 Hz driving, 4 Hz parked
				}

				long elapsed = nowMs - lastFastPushMs;
				long heartbeatMs = parkedQuiet ? 5000L : 500L;
				boolean sigDelta = Math.abs(liveSpeedKmh - lastPushedSpeed) >= 0.20
						|| Math.abs(wrap180(liveHeading - lastPushedHeading)) >= 0.30
						|| Math.abs(curPitchDeg - lastPushedPitch) >= 0.10
						|| Math.abs(curRollDeg - lastPushedRoll) >= 0.10
						|| Math.abs(curLonG - lastPushedLonG) >= 0.010
						|| Math.abs(curLatG - lastPushedLatG) >= 0.010;
				pushNow = (fastPushDirty && (!parkedQuiet || sigDelta)) || elapsed >= heartbeatMs;
				if (pushNow) {
					fastPushDirty = false;
					lastFastPushMs = nowMs;
					lastPushedSpeed = liveSpeedKmh;
					lastPushedHeading = liveHeading;
					lastPushedPitch = curPitchDeg;
					lastPushedRoll = curRollDeg;
					lastPushedLonG = curLonG;
					lastPushedLatG = curLatG;
				}
			}
			if (pushNow) {
				pushFastSensorFrameIfVisible();
			}
			if (cockpitVisible) {
				sensorHandler.postDelayed(this, nextDelayMs);
			}
		}
	};

	private final SensorEventListener sensorListener = new SensorEventListener() {
		@Override
		public void onSensorChanged(SensorEvent event) {
			handleSensorEvent(event);
		}

		@Override
		public void onAccuracyChanged(Sensor sensor, int accuracy) {
		}
	};

	private final SharedPreferences.OnSharedPreferenceChangeListener prefsSyncListener = (sp, key) -> {
		if (KEY_STATE_JSON.equals(key)) {
			syncAutoZeroConfigFromPrefs();
		}
	};

	private CockpitTelemetryEngine(@NonNull Context ctx) {
		this.appCtx = ctx.getApplicationContext();
		this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
		this.sensorThread = new HandlerThread("PermataTelemetrySensor", Process.THREAD_PRIORITY_BACKGROUND);
		this.sensorThread.setDaemon(true);
		this.sensorThread.start();
		this.sensorHandler = new Handler(this.sensorThread.getLooper());
		this.imuEnabled = prefs.getBoolean(KEY_IMU_ENABLED, true);
		this.mountYawLocked = prefs.getBoolean(KEY_IMU_YAW_LOCKED, false);
		String initCompleted = prefs.getString(KEY_NATIVE_COMPLETED_TRIPS, "");
		this.cachedHasCompletedTrips = (initCompleted != null && initCompleted.length() > 2);
		if (this.mountYawLocked) {
			this.mountYawRad = Double.longBitsToDouble(prefs.getLong(KEY_IMU_YAW_RAD, 0L));
		}
		syncAutoZeroConfigFromPrefs();
		this.prefs.registerOnSharedPreferenceChangeListener(prefsSyncListener);
	}

	public void syncAutoZeroConfigFromPrefs() {
		try {
			String raw = prefs.getString(KEY_STATE_JSON, "");
			if (raw == null || raw.isEmpty()) return;
			JSONObject root = new JSONObject(raw);
			JSONObject az = root.optJSONObject("autoZero");
			JSONObject tel = root.optJSONObject("telemetry");
			boolean profileChanged = false;
			synchronized (lock) {
				if (az != null) {
					double sSec = clamp(az.optDouble("startupLockSec", 1.5), 0.5, 4.0);
					double mSec = clamp(az.optDouble("microShiftSec", 2.0), 0.6, 5.0);
					double rSec = clamp(az.optDouble("cruiseRollSec", 9.0), 3.0, 30.0);
					double pSec = clamp(az.optDouble("cruisePitchSec", 14.0), 4.0, 35.0);
					double gSec = clamp(az.optDouble("cruiseGBiasSec", 10.0), 3.0, 25.0);
					cfgStartupDwellMs = Math.round(sSec * 1000.0);
					cfgMicroShiftMs = Math.round(mSec * 1000.0);
					cfgCruiseRollTauSec = rSec;
					cfgCruisePitchTauSec = pSec;
					cfgCruiseGBiasTauSec = gSec;
					gpsFusionEnabled = az.optBoolean("gpsFusionOn", true);
				}
				if (tel != null) {
					String prof = tel.optString("powerProfile", "balanced");
					int newCode = "performance".equals(prof) ? 0 : ("saver".equals(prof) ? 2 : 1);
					if (newCode != powerProfileCode) {
						powerProfileCode = newCode;
						profileChanged = true;
					}
					double dwellMin = clamp(tel.optDouble("tripDwellMin", 5.0), 1.0, 30.0);
					cfgTripDwellSec = dwellMin * 60.0;
				}
			}
			if (profileChanged && locationUpdatesActive) {
				sensorHandler.post(() -> {
					updateAdaptiveLocationRateInternal();
					syncSensorRegistrationInternal();
				});
			}
		} catch (Exception ignored) {
		}
	}

	@NonNull
	public static CockpitTelemetryEngine getInstance(@NonNull Context ctx) {
		CockpitTelemetryEngine inst = INSTANCE;
		if (inst == null) {
			synchronized (CockpitTelemetryEngine.class) {
				inst = INSTANCE;
				if (inst == null) {
					inst = new CockpitTelemetryEngine(ctx);
					INSTANCE = inst;
				}
			}
		}
		return inst;
	}

	// =========================================================================
	// @Keep Static Lifecycle Hooks (invoked from MainActivityDelegate safely)
	// =========================================================================

	@Keep
	public static void onAppActivityActive(@NonNull Context ctx, int activityToken, boolean isCarMode) {
		getInstance(ctx).onActivityActiveInternal(activityToken, isCarMode);
	}

	@Keep
	public static void onAppActivityPaused(@NonNull Context ctx) {
		getInstance(ctx).flushActiveTripNow();
	}

	@Keep
	public static void onAppActivityDestroyed(@NonNull Context ctx, int activityToken) {
		getInstance(ctx).onActivityDestroyedInternal(activityToken);
	}

	/**
	 * Called reflectively by PermataMediaService during NUCLEAR_TEARDOWN when the car disconnects
	 * so an active driving trip is finalized and persisted immediately rather than waiting for the
	 * next app launch. Does not lazily instantiate or spin up sensors if no engine instance exists.
	 */
	@Keep
	public static void finalizeActiveTripOnCarDisconnect(@Nullable Context ctx) {
		CockpitTelemetryEngine inst = INSTANCE;
		if (inst == null) return;
		inst.finalizeActiveTripOnCarDisconnectInternal();
	}

	private boolean shouldRunLocationLocked() {
		return carMode || cockpitVisible
				|| "driving".equals(tripState) || "arming".equals(tripState)
				|| liveSpeedKmh >= 3.0;
	}

	private void onActivityActiveInternal(int activityToken, boolean isCarMode) {
		sensorHandler.post(() -> {
			boolean needGps;
			synchronized (lock) {
				activeActivityTokens.add(activityToken);
				if (isCarMode) carActivityTokens.add(activityToken);
				this.carMode = !carActivityTokens.isEmpty();
				needGps = shouldRunLocationLocked();
			}
			recoverPersistedTripOnStart(isCarMode);
			if (needGps) {
				startLocationUpdatesInternal();
			} else {
				pauseLocationForPhoneIdleInternal();
			}
		});
	}

	private void onActivityDestroyedInternal(int activityToken) {
		flushActiveTripNow();
		sensorHandler.post(() -> {
			boolean shouldStop;
			boolean pausePhoneIdle = false;
			synchronized (lock) {
				activeActivityTokens.remove(activityToken);
				carActivityTokens.remove(activityToken);
				this.carMode = !carActivityTokens.isEmpty();
				shouldStop = activeActivityTokens.isEmpty();
				if (!shouldStop) {
					pausePhoneIdle = !shouldRunLocationLocked();
				}
			}
			if (shouldStop) {
				stopLocationUpdatesInternal();
			} else if (pausePhoneIdle) {
				pauseLocationForPhoneIdleInternal();
			}
		});
	}

	private int recomputeAggregateVisibilityLocked() {
		int visCount = 0;
		for (int i = listenerEntries.size() - 1; i >= 0; i--) {
			ListenerEntry e = listenerEntries.get(i);
			if (e.ref.get() == null) {
				listenerEntries.remove(i);
			} else if (e.visible) {
				visCount++;
			}
		}
		this.cockpitVisible = (visCount > 0);
		return visCount;
	}

	@NonNull
	private ListenerEntry upsertListenerLocked(@NonNull TelemetryListener listener, boolean isCarMode) {
		ListenerEntry found = null;
		for (int i = listenerEntries.size() - 1; i >= 0; i--) {
			ListenerEntry e = listenerEntries.get(i);
			TelemetryListener cur = e.ref.get();
			if (cur == null) {
				listenerEntries.remove(i);
			} else if (cur == listener) {
				found = e;
				if (isCarMode) e.carMode = true;
			}
		}
		if (found == null) {
			found = new ListenerEntry(listener, isCarMode);
			listenerEntries.add(found);
		}
		if (isCarMode) this.carMode = true;
		return found;
	}

	public void attachListener(@Nullable TelemetryListener listener, boolean isCarMode) {
		synchronized (lock) {
			if (listener != null) {
				upsertListenerLocked(listener, isCarMode);
			} else if (isCarMode) {
				this.carMode = true;
			}
		}
		sensorHandler.post(() -> {
			recoverPersistedTripOnStart(isCarMode);
			boolean needGps;
			synchronized (lock) {
				needGps = shouldRunLocationLocked();
			}
			if (needGps) {
				startLocationUpdatesInternal();
			}
		});
	}

	public void detachListener(@Nullable TelemetryListener listener) {
		boolean anyVisible;
		synchronized (lock) {
			if (listener == null) {
				listenerEntries.clear();
			} else {
				for (int i = listenerEntries.size() - 1; i >= 0; i--) {
					TelemetryListener cur = listenerEntries.get(i).ref.get();
					if (cur == null || cur == listener) {
						listenerEntries.remove(i);
					}
				}
			}
			anyVisible = recomputeAggregateVisibilityLocked() > 0;
		}
		scheduleVisibilityApply(anyVisible);
	}

	public void setCockpitVisible(@NonNull TelemetryListener listener, boolean visible, boolean isCarMode) {
		boolean prevVisible;
		boolean anyVisible;
		int visCount;
		synchronized (lock) {
			prevVisible = this.cockpitVisible;
			ListenerEntry entry = upsertListenerLocked(listener, isCarMode);
			entry.visible = visible;
			visCount = recomputeAggregateVisibilityLocked();
			anyVisible = visCount > 0;
			if (anyVisible) {
				lastFastPushMs = 0L;
				fastPushDirty = true;
			}
		}
		if (prevVisible != anyVisible) {
			Log.i("[" + MODULE_VER + "] CockpitTelemetryEngine: Cockpit push -> "
					+ (anyVisible ? "ACTIVE" : "PAUSED") + " (visListeners=" + visCount + ", car=" + isCarMode + ")");
		}
		scheduleVisibilityApply(anyVisible);
	}

	public void setCockpitVisible(boolean visible) {
		boolean anyVisible;
		synchronized (lock) {
			for (int i = listenerEntries.size() - 1; i >= 0; i--) {
				ListenerEntry e = listenerEntries.get(i);
				if (e.ref.get() == null) listenerEntries.remove(i);
				else e.visible = visible;
			}
			anyVisible = recomputeAggregateVisibilityLocked() > 0;
			if (anyVisible) {
				lastFastPushMs = 0L;
				fastPushDirty = true;
			}
		}
		scheduleVisibilityApply(anyVisible);
	}

	private void scheduleVisibilityApply(boolean anyVisible) {
		sensorHandler.post(() -> {
			if (anyVisible && cockpitVisible) {
				startLocationUpdatesInternal();
				updateAdaptiveLocationRateInternal();
				syncSensorRegistrationInternal();
				if (locationUpdatesActive && currentWatchdogMs > 1000L) {
					currentWatchdogMs = 1000L;
					sensorHandler.removeCallbacks(dwellWatchdog);
					sensorHandler.postDelayed(dwellWatchdog, 1000L);
				}
				notifyListenerIfVisible();
				pushFastSensorFrameIfVisible();
				sensorHandler.removeCallbacks(fastPushLoop);
				sensorHandler.postDelayed(fastPushLoop, FAST_PUSH_INTERVAL_MS);
			} else if (!cockpitVisible) {
				sensorHandler.removeCallbacks(fastPushLoop);
				syncSensorRegistrationInternal();
				boolean needGps;
				synchronized (lock) {
					needGps = shouldRunLocationLocked();
				}
				if (!needGps) {
					pauseLocationForPhoneIdleInternal();
				} else {
					updateAdaptiveLocationRateInternal();
				}
			}
		});
	}

	public void recalibrateImu() {
		synchronized (lock) {
			if (hasUpPhone) {
				System.arraycopy(upPhone, 0, mountUpPhone, 0, 3);
				System.arraycopy(upPhone, 0, zeroUpPhone, 0, 3);
				hasMountUp = true;
				hasZeroUp = true;
				mountStaticLocked = true;
			} else {
				hasMountUp = false;
				hasZeroUp = false;
				mountStaticLocked = false;
			}
			staticDwellStartMs = 0L;
			staticUpSumX = 0.0; staticUpSumY = 0.0; staticUpSumZ = 0.0; staticUpSamples = 0;
			hasStaticRefUp = false;
			microShiftPending = false;
			microShiftStartMs = 0L;
			microShiftSamples = 0;
			remountExceedStartMs = 0L;
			gyroDisturbStartMs = 0L;
			lastRoadShockMs = 0L;
			mountYawRad = 0.0;
			mountYawLocked = false;
			yawSinSum = 0.0;
			yawCosSum = 0.0;
			yawAlignSamples = 0;
			phoneDisturbed = false;
			disturbedUntilMs = 0L;
			curPitchDeg = 0.0;
			curRollDeg = 0.0;
			curLatG = 0.0;
			curLonG = 0.0;
			curTotalG = 0.0;
			climbRateMpm = 0.0;
			biasLonG = 0.0;
			biasLatG = 0.0;
			yawRateRadSec = 0.0;
			pitchRateDegSec = 0.0;
			rollRateDegSec = 0.0;
			imuModeCode = (imuEnabled && hasHwGameRot) ? 1 : 0;
			fastPushDirty = true;
		}
		prefs.edit().remove(KEY_IMU_YAW_RAD).putBoolean(KEY_IMU_YAW_LOCKED, false).apply();
		Log.i("CockpitTelemetryEngine: [IMU] manual auto-zero & recalibration triggered");
		pushFastSensorFrameIfVisible();
	}

	public void setImuEnabled(boolean enabled) {
		this.imuEnabled = enabled;
		prefs.edit().putBoolean(KEY_IMU_ENABLED, enabled).apply();
		synchronized (lock) {
			if (!enabled) {
				imuModeCode = 0;
			} else if (hasHwGameRot) {
				imuModeCode = mountYawLocked ? 2 : 1;
			}
			fastPushDirty = true;
		}
		sensorHandler.post(this::syncSensorRegistrationInternal);
		pushFastSensorFrameIfVisible();
	}

	public boolean isImuEnabled() {
		return imuEnabled;
	}

	public void resetPerfTimer() {
		synchronized (lock) {
			perfStateCode = liveSpeedKmh < 1.5 ? 1 : 0;
			perfStartMs = 0L;
			perf060Sec = 0.0;
			perf0100Sec = 0.0;
			perfBest0100Sec = 0.0;
			perfElapsedSec = 0.0;
			harshBrakeCount = 0;
			hardAccelCount = 0;
			peakG = 0.0;
			ecoScore = 94.0;
			fastPushDirty = true;
		}
		pushFastSensorFrameIfVisible();
		notifyListenerIfVisible();
	}

	// =========================================================================
	// LocationManager Registration (App-Scoped, Never Stopped on Tab Switch)
	// =========================================================================

	@SuppressLint("MissingPermission")
	private void startLocationUpdatesInternal() {
		if (locationUpdatesActive) return;
		boolean fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
		boolean coarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
		if (!fine && !coarse) return;

		LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
		if (lm == null) return;

		long targetIntervalMs = computeDesiredGpsIntervalMs();
		currentGpsIntervalMs = targetIntervalMs;
		boolean gpsRegistered = false;
		boolean fusedRegistered = false;
		if (fine) {
			gpsRegistered = registerProviderSafe(lm, LocationManager.GPS_PROVIDER, targetIntervalMs);
		}
		boolean registered = gpsRegistered;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			// When hardware GPS is active, keep FUSED_PROVIDER at a slow backup cadence (indoor/tunnel fallback)
			// instead of duplicating 2 Hz Wi-Fi/Cell/BLE scans whose fixes are discarded within 5 s of GPS.
			long fusedIntervalMs = gpsRegistered ? Math.max(targetIntervalMs * 4L, 5000L) : targetIntervalMs;
			fusedRegistered = registerProviderSafe(lm, LocationManager.FUSED_PROVIDER, fusedIntervalMs);
			registered |= fusedRegistered;
		}
		// v3.9.10: Skip redundant NETWORK_PROVIDER when Android 12+ FUSED_PROVIDER is active (saves Wi-Fi/Cell scans)
		if (!fusedRegistered) {
			long netIntervalMs = gpsRegistered ? Math.max(targetIntervalMs * 4L, 5000L) : targetIntervalMs;
			registered |= registerProviderSafe(lm, LocationManager.NETWORK_PROVIDER, netIntervalMs);
		}
		if (!registered) {
			registered = registerProviderSafe(lm, LocationManager.PASSIVE_PROVIDER, targetIntervalMs);
		}
		locationUpdatesActive = registered;
		if (registered) {
			sensorHandler.removeCallbacks(dwellWatchdog);
			sensorHandler.postDelayed(dwellWatchdog, 1000L);
			Location seed = getBestLastKnownLocation(lm, fine);
			if (seed != null) {
				handleLocationFix(seed, true);
			}
			syncSensorRegistrationInternal();
			Log.i("[" + MODULE_VER + "] CockpitTelemetryEngine: native 2 Hz GPS/Fused + IMU sensor engine started (background HandlerThread)");
		}
	}

	private void pauseLocationForPhoneIdleInternal() {
		if (!locationUpdatesActive) return;
		locationUpdatesActive = false;
		sensorHandler.removeCallbacks(dwellWatchdog);
		try {
			LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
			if (lm != null) {
				lm.removeUpdates(locationListener);
			}
		} catch (Exception ex) {
			Log.d(ex, "CockpitTelemetryEngine: failed pausing phone-idle location updates");
		}
		Log.i("[" + MODULE_VER + "] CockpitTelemetryEngine: [PWR] GNSS paused (phone non-driving background)");
	}

	private void stopLocationUpdatesInternal() {
		sensorHandler.removeCallbacks(fastPushLoop);
		unregisterSensorsInternal();
		synchronized (lock) {
			// v3.9.7 fix (Permata_6.log): allow warm-process singleton to cleanly re-evaluate & finalize
			// persisted/in-RAM trips AND re-run startup static phone-mount auto-zeroing on next car launch!
			bootRecovered = false;
			mountStaticLocked = false;
			staticDwellStartMs = 0L;
			staticUpSumX = 0.0; staticUpSumY = 0.0; staticUpSumZ = 0.0; staticUpSamples = 0;
			hasStaticRefUp = false;
			microShiftPending = false;
			microShiftStartMs = 0L;
			microShiftSamples = 0;
			remountExceedStartMs = 0L;
			gyroDisturbStartMs = 0L;
			lastRoadShockMs = 0L;
			lastGyroNs = 0L;
			lastLinAccNs = 0L;
			lastSteadyCruiseNs = 0L;
			hasGradeRef = false;
			latestGpsLonG = 0.0;
			latestGpsLatG = 0.0;
			latestGpsYawRateRadSec = 0.0;
			latestGpsGradeDeg = 0.0;
			latestGpsClimbMpm = 0.0;
		}
		if (!locationUpdatesActive) return;
		locationUpdatesActive = false;
		sensorHandler.removeCallbacks(dwellWatchdog);
		try {
			LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
			if (lm != null) {
				lm.removeUpdates(locationListener);
			}
		} catch (Exception ex) {
			Log.d(ex, "CockpitTelemetryEngine: failed removing location updates");
		}
		Log.i("CockpitTelemetryEngine: native GPS & IMU sensors stopped (all activities destroyed)");
	}

	private long computeDesiredGpsIntervalMs() {
		long nowMs = System.currentTimeMillis();
		boolean vis = cockpitVisible;
		synchronized (lock) {
			boolean drivingOrArming = "driving".equals(tripState) || "arming".equals(tripState) || liveSpeedKmh >= 3.0;
			boolean parkedLong = (liveSpeedKmh < 2.0) && "idle".equals(tripState)
					&& parkedIdleSinceMs > 0L && (nowMs - parkedIdleSinceMs) >= 12_000L;
			if (!vis) {
				// Cockpit hidden (IPTV / YouTube / WebBrowser / Folders): keep trip logger accurate
				// at 0.5 Hz while driving and 0.25 Hz while idle/parked; snaps back to 2 Hz instantly on return.
				if (drivingOrArming) return (powerProfileCode == 0) ? 1000L : 2000L;
				return (powerProfileCode == 0) ? 2000L : 4000L;
			}
			if (powerProfileCode == 0) {
				return GPS_UPDATE_INTERVAL_MS; // 500 ms Performance
			}
			if (powerProfileCode == 2) {
				return parkedLong ? 3000L : 1000L; // 1 Hz driving, 3 s parked (Battery Saver)
			}
			// Balanced: 500 ms (2 Hz) driving; 2 s when parked & idle
			return parkedLong ? 2000L : GPS_UPDATE_INTERVAL_MS;
		}
	}

	@SuppressLint("MissingPermission")
	private void updateAdaptiveLocationRateInternal() {
		if (!locationUpdatesActive) return;
		long desired = computeDesiredGpsIntervalMs();
		if (desired == currentGpsIntervalMs) return;
		LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
		if (lm == null) return;
		try {
			lm.removeUpdates(locationListener);
			boolean fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
			boolean gpsRegistered = fine && registerProviderSafe(lm, LocationManager.GPS_PROVIDER, desired);
			boolean fusedRegistered = false;
			boolean registered = gpsRegistered;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
				long fusedIntervalMs = gpsRegistered ? Math.max(desired * 4L, 5000L) : desired;
				fusedRegistered = registerProviderSafe(lm, LocationManager.FUSED_PROVIDER, fusedIntervalMs);
				registered |= fusedRegistered;
			}
			if (!fusedRegistered) {
				long netIntervalMs = gpsRegistered ? Math.max(desired * 4L, 5000L) : desired;
				registered |= registerProviderSafe(lm, LocationManager.NETWORK_PROVIDER, netIntervalMs);
			}
			if (!registered) registered = registerProviderSafe(lm, LocationManager.PASSIVE_PROVIDER, desired);
			locationUpdatesActive = registered;
			if (registered) {
				currentGpsIntervalMs = desired;
				Log.i("[" + MODULE_VER + "] CockpitTelemetryEngine: [PWR] adaptive GPS interval -> " + desired
						+ "ms (visible=" + cockpitVisible + ", profile=" + powerProfileCode + ")");
			}
		} catch (Exception ex) {
			Log.d(ex, "CockpitTelemetryEngine: adaptive GPS update skipped");
		}
	}

	private void syncSensorRegistrationInternal() {
		// Hardware IMU, compass, and barometer only drive visual Cockpit gauges.
		// When Cockpit is hidden, put ALL hardware sensors to sleep (0 sensor interrupts/sec);
		// GPS-based trip logging, curves, peakG, and ecoScore continue seamlessly at full accuracy.
		if (!cockpitVisible) {
			unregisterSensorsInternal();
			return;
		}
		boolean parkedQuiet;
		int prof;
		long nowMs = System.currentTimeMillis();
		synchronized (lock) {
			parkedQuiet = (liveSpeedKmh < 1.5) && "idle".equals(tripState)
					&& parkedIdleSinceMs > 0L && (nowMs - parkedIdleSinceMs) >= 10_000L;
			prof = powerProfileCode;
		}
		int targetDelay;
		int maxLatencyUs;
		if (prof == 0) {
			targetDelay = SensorManager.SENSOR_DELAY_GAME;
			maxLatencyUs = 0;
		} else if (prof == 2) {
			targetDelay = SensorManager.SENSOR_DELAY_UI;
			maxLatencyUs = parkedQuiet ? 250_000 : 80_000;
		} else {
			targetDelay = parkedQuiet ? SensorManager.SENSOR_DELAY_UI : SensorManager.SENSOR_DELAY_GAME;
			// Hardware FIFO batching synced with 20 Hz (50ms) UI push: 0 ms visual lag, 3x fewer AP CPU wakeups
			maxLatencyUs = parkedQuiet ? 180_000 : 35_000;
		}
		if (sensorsRegistered && sensorsRegisteredForVisible
				&& currentSensorDelay == targetDelay && currentSensorLatencyUs == maxLatencyUs) {
			return;
		}
		unregisterSensorsInternal();

		SensorManager sm = (SensorManager) appCtx.getSystemService(Context.SENSOR_SERVICE);
		if (sm == null) return;

		boolean any = false;
		Sensor linAcc = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
		if (linAcc != null && imuEnabled) {
			hasHwLinAcc = true;
			any |= sm.registerListener(sensorListener, linAcc, targetDelay, maxLatencyUs, sensorHandler);
		} else {
			hasHwLinAcc = false;
			Sensor rawAcc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
			if (rawAcc != null && imuEnabled) {
				any |= sm.registerListener(sensorListener, rawAcc, targetDelay, maxLatencyUs, sensorHandler);
			}
		}

		Sensor gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
		if (gyro != null && imuEnabled) {
			hasHwGyro = true;
			any |= sm.registerListener(sensorListener, gyro, targetDelay, maxLatencyUs, sensorHandler);
		} else {
			hasHwGyro = false;
		}

		Sensor gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
		if (gameRot != null) {
			hasHwGameRot = true;
			any |= sm.registerListener(sensorListener, gameRot, targetDelay, maxLatencyUs, sensorHandler);
		} else {
			hasHwGameRot = false;
		}

		Sensor rotVec = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
		if (rotVec != null) {
			hasHwCompassRot = true;
			any |= sm.registerListener(sensorListener, rotVec, SensorManager.SENSOR_DELAY_UI,
					parkedQuiet ? 250_000 : 80_000, sensorHandler);
		} else {
			hasHwCompassRot = false;
		}
		Sensor pressure = sm.getDefaultSensor(Sensor.TYPE_PRESSURE);
		if (pressure != null) {
			hasBarometer = true;
			any |= sm.registerListener(sensorListener, pressure, SensorManager.SENSOR_DELAY_NORMAL,
					500_000, sensorHandler);
		} else {
			hasBarometer = false;
		}

		sensorsRegistered = any;
		sensorsRegisteredForVisible = true;
		currentSensorDelay = targetDelay;
		currentSensorLatencyUs = maxLatencyUs;
		synchronized (lock) {
			if (!imuEnabled || !hasHwGameRot) {
				imuModeCode = 0;
			} else {
				imuModeCode = mountYawLocked ? 2 : 1;
			}
		}
	}

	private void unregisterSensorsInternal() {
		if (!sensorsRegistered) return;
		sensorsRegistered = false;
		sensorsRegisteredForVisible = false;
		currentSensorDelay = -1;
		currentSensorLatencyUs = -1;
		synchronized (lock) {
			// Reset delta-time anchors so resuming Cockpit has zero dt spike while preserving mount auto-zero lock!
			lastGyroNs = 0L;
			lastLinAccNs = 0L;
			lastSteadyCruiseNs = 0L;
			yawRateRadSec = 0.0;
			// Fallback to GPS-computed G-force/eco metrics while IMU hardware sleeps off-screen
			if (imuModeCode == 2) imuModeCode = 0;
		}
		try {
			SensorManager sm = (SensorManager) appCtx.getSystemService(Context.SENSOR_SERVICE);
			if (sm != null) sm.unregisterListener(sensorListener);
		} catch (Exception ignored) {
		}
	}

	private static double wrap180(double deg) {
		double d = deg % 360.0;
		if (d > 180.0) d -= 360.0;
		if (d < -180.0) d += 360.0;
		return d;
	}

	private static double wrap360(double deg) {
		double d = deg % 360.0;
		return d < 0.0 ? d + 360.0 : d;
	}

	private void handleSensorEvent(@NonNull SensorEvent event) {
		int type = event.sensor.getType();
		long nowMs = System.currentTimeMillis();

		if (type == Sensor.TYPE_PRESSURE && event.values.length >= 1) {
			double hpa = event.values[0];
			if (hpa > 300.0 && hpa < 1100.0) {
				synchronized (lock) {
					hasBarometer = true;
					// Reject sudden cabin AC / door-slam pressure spikes (> 0.65 hPa jump)
					if (baroHpa > 300.0 && Math.abs(hpa - baroHpa) > 0.65) {
						baroHpa = baroHpa * 0.96 + hpa * 0.04;
					} else {
						baroHpa = (baroHpa <= 0.0) ? hpa : (baroHpa * 0.86 + hpa * 0.14);
					}
					double rawBaroAlt = 44330.0 * (1.0 - Math.pow(baroHpa / 1013.25, 0.1903));
					if (!hasBaroOffset) {
						baroAltOffsetM = lastAltM - rawBaroAlt;
						hasBaroOffset = true;
					}
					baroLiveAltM = rawBaroAlt + baroAltOffsetM;
					if (lastClimbSampleMs == 0L) {
						lastClimbSampleMs = nowMs;
						lastClimbAltM = baroLiveAltM;
					} else if ((nowMs - lastClimbSampleMs) >= 1200L) {
						double dtMin = (nowMs - lastClimbSampleMs) / 60000.0;
						double rate = (baroLiveAltM - lastClimbAltM) / Math.max(0.01, dtMin);
						if (liveSpeedKmh < 1.5) {
							// Auto-zero barometric thermal drift when car is parked!
							climbRateMpm *= 0.45;
							if (Math.abs(climbRateMpm) < 0.3) climbRateMpm = 0.0;
						} else {
							climbRateMpm = climbRateMpm * 0.62 + clamp(rate, -60.0, 60.0) * 0.38;
						}
						lastClimbAltM = baroLiveAltM;
						lastClimbSampleMs = nowMs;
					}
					fastPushDirty = true;
				}
			}
			return;
		}

		// v3.9.7: 50 Hz Gyroscope — Vehicle Yaw-Rate, Pitch/Roll Rate, ZUPT Bias Tracking & Continuous Heading
		if (type == Sensor.TYPE_GYROSCOPE && event.values.length >= 3) {
			long tsNs = event.timestamp;
			synchronized (lock) {
				if (!imuEnabled) return;
				double dt = (lastGyroNs > 0L) ? clamp((tsNs - lastGyroNs) * 1e-9, 0.002, 0.10) : 0.02;
				lastGyroNs = tsNs;

				float gx = event.values[0];
				float gy = event.values[1];
				float gz = event.values[2];
				double gMag = Math.sqrt(gx * gx + gy * gy + gz * gz);
				latestGyroMagRadSec = latestGyroMagRadSec * 0.65 + gMag * 0.35;

				// ZUPT Gyro Bias Tracking when phone is stationary & calm
				if (!phoneDisturbed && liveSpeedKmh < 1.5 && gMag < 0.065) {
					gyroBias[0] = gyroBias[0] * 0.98f + gx * 0.02f;
					gyroBias[1] = gyroBias[1] * 0.98f + gy * 0.02f;
					gyroBias[2] = gyroBias[2] * 0.98f + gz * 0.02f;
				}

				double wx = gx - gyroBias[0];
				double wy = gy - gyroBias[1];
				double wz = gz - gyroBias[2];
				double calMag = Math.sqrt(wx * wx + wy * wy + wz * wz);

				// v3.9.9 Hardened Hand-Pickup Detector:
				// Only triggers when PARKED (< 4 km/h) AND sustained > 2.2 rad/s for >= 280ms.
				// Road bumps, potholes, speed humps & steering turns while driving NEVER unlock the mount!
				if (liveSpeedKmh < 4.0 && calMag > 2.20) {
					if (gyroDisturbStartMs == 0L) {
						gyroDisturbStartMs = nowMs;
					} else if ((nowMs - gyroDisturbStartMs) >= 280L) {
						phoneDisturbed = true;
						disturbedUntilMs = nowMs + 1200L;
						stableSinceMs = 0L;
						gyroDisturbStartMs = 0L;
						// Do NOT wipe mountStaticLocked here — let sustained tilt verifier decide if mount actually moved!
					}
				} else {
					gyroDisturbStartMs = 0L;
					if (phoneDisturbed && nowMs >= disturbedUntilMs && calMag < 0.35) {
						phoneDisturbed = false;
						if (mountStaticLocked && imuEnabled) {
							imuModeCode = mountYawLocked ? 2 : 1;
						}
					}
				}

				if (hasUpPhone && !phoneDisturbed) {
					float[] refUp = hasZeroUp ? zeroUpPhone : upPhone;
					double rawYawRate = -(wx * refUp[0] + wy * refUp[1] + wz * refUp[2]);
					yawRateRadSec = yawRateRadSec * 0.72 + rawYawRate * 0.28;

					computeHorizontalBasisInto(refUp, scratchBasis);
					double[] basis = scratchBasis;
					double c = Math.cos(mountYawRad);
					double s = Math.sin(mountYawRad);
					double fx = basis[0] * c + basis[3] * s;
					double fy = basis[1] * c + basis[4] * s;
					double fz = basis[2] * c + basis[5] * s;
					double rx = -basis[0] * s + basis[3] * c;
					double ry = -basis[1] * s + basis[4] * c;
					double rz = -basis[2] * s + basis[5] * c;

					double pRate = Math.toDegrees(wx * rx + wy * ry + wz * rz);
					double rRate = Math.toDegrees(wx * fx + wy * fy + wz * fz);
					pitchRateDegSec = pitchRateDegSec * 0.70 + pRate * 0.30;
					rollRateDegSec = rollRateDegSec * 0.70 + rRate * 0.30;

					if (!hasFusedHeading) {
						fusedHeadingDeg = liveHeading;
						hasFusedHeading = true;
					}
					double dYawDeg = Math.toDegrees(yawRateRadSec * dt);
					if (Math.abs(dYawDeg) < 25.0) {
						fusedHeadingDeg = wrap360(fusedHeadingDeg + dYawDeg);
						if (hasHwCompassVal && liveSpeedKmh < 10.0) {
							double calCompass = wrap360(hwCompassDeg + (hasMagCabinOffset ? magCabinOffsetDeg : 0.0));
							double magErr = wrap180(calCompass - fusedHeadingDeg);
							fusedHeadingDeg = wrap360(fusedHeadingDeg + magErr * (0.035 * Math.min(1.0, dt * 50.0)));
						}
						liveHeading = fusedHeadingDeg;
						fastPushDirty = true;
					}

					if (mountStaticLocked) {
						curPitchDeg = clamp(curPitchDeg + pitchRateDegSec * dt * 0.65, -30.0, 30.0);
						curRollDeg = clamp(curRollDeg + rollRateDegSec * dt * 0.65, -30.0, 30.0);
					}
				}
			}
			return;
		}

		if (type == Sensor.TYPE_ROTATION_VECTOR) {
			try {
				SensorManager.getRotationMatrixFromVector(rotMatWorld, event.values);
				SensorManager.getOrientation(rotMatWorld, orientAngles);
				double azDeg = wrap360(Math.toDegrees(orientAngles[0]));
				synchronized (lock) {
					if (!hasHwCompassVal) {
						hwCompassDeg = azDeg;
						hasHwCompassVal = true;
					} else {
						double diff = wrap180(azDeg - hwCompassDeg);
						hwCompassDeg = wrap360(hwCompassDeg + diff * 0.20);
					}
					double calMag = wrap360(hwCompassDeg + (hasMagCabinOffset ? magCabinOffsetDeg : 0.0));
					if (!hasFusedHeading) {
						fusedHeadingDeg = calMag;
						hasFusedHeading = true;
					}
					if (!hasHwGyro && liveSpeedKmh < 10.0) {
						double err = wrap180(calMag - fusedHeadingDeg);
						fusedHeadingDeg = wrap360(fusedHeadingDeg + err * 0.16);
						liveHeading = fusedHeadingDeg;
						headingSrcCode = 1;
						fastPushDirty = true;
					} else if (liveSpeedKmh < 10.0) {
						headingSrcCode = 1;
					}
				}
			} catch (Exception ignored) {
			}
			return;
		}

		// v3.9.7: Startup Static-Dwell Orientation Auto-Zeroing + Micro-Shift Re-Zero + Straight-Cruise Leveling
		if (type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
			try {
				SensorManager.getRotationMatrixFromVector(rotMatGame, event.values);
				float ux = rotMatGame[6], uy = rotMatGame[7], uz = rotMatGame[8];
				float norm = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
				if (norm > 0.01f) {
					ux /= norm; uy /= norm; uz /= norm;
				}
				long tsNs = event.timestamp;
				synchronized (lock) {
					upPhone[0] = ux; upPhone[1] = uy; upPhone[2] = uz;
					hasUpPhone = true;

					// -----------------------------------------------------------------
					// PHASE A: STARTUP STATIC-DWELL AUTO-ZEROING + DRIVING AUTO-RECOVERY
					// Parked: exact calm gravity lock (0.0 deg Pitch & Roll guaranteed).
					// Moving (>= 5 km/h): vibration-tolerant rolling auto-lock so the
					// horizon NEVER gets stuck flat while driving!
					// -----------------------------------------------------------------
					if (!mountStaticLocked) {
						boolean moving = liveSpeedKmh >= 5.0;
						boolean calm = moving
								? ((!hasHwGyro || latestGyroMagRadSec < 0.32) && latestLinAccMagMs2 < 2.40)
								: ((!hasHwGyro || latestGyroMagRadSec < 0.095) && latestLinAccMagMs2 < 0.78);
						double maxDeltaDeg = moving ? 4.0 : 1.5;
						long reqDwellMs = moving ? Math.min(cfgStartupDwellMs, 1000L) : cfgStartupDwellMs;

						if (!hasStaticRefUp) {
							staticRefUp[0] = ux; staticRefUp[1] = uy; staticRefUp[2] = uz;
							hasStaticRefUp = true;
							staticDwellStartMs = nowMs;
							staticUpSumX = ux; staticUpSumY = uy; staticUpSumZ = uz;
							staticUpSamples = 1;
						} else {
							double dotRef = clamp(ux * staticRefUp[0] + uy * staticRefUp[1] + uz * staticRefUp[2], -1.0, 1.0);
							double deltaRefDeg = Math.toDegrees(Math.acos(dotRef));
							if (calm && deltaRefDeg < maxDeltaDeg) {
								staticUpSumX += ux;
								staticUpSumY += uy;
								staticUpSumZ += uz;
								staticUpSamples++;
								staticRefUp[0] = staticRefUp[0] * 0.9f + ux * 0.1f;
								staticRefUp[1] = staticRefUp[1] * 0.9f + uy * 0.1f;
								staticRefUp[2] = staticRefUp[2] * 0.9f + uz * 0.1f;
								int minSamples = Math.max(4, (int) Math.round(reqDwellMs / 180.0));
								if ((nowMs - staticDwellStartMs) >= reqDwellMs && staticUpSamples >= minSamples) {
									double sn = Math.sqrt(staticUpSumX * staticUpSumX + staticUpSumY * staticUpSumY + staticUpSumZ * staticUpSumZ);
									if (sn > 0.01) {
										float axU = (float) (staticUpSumX / sn);
										float ayU = (float) (staticUpSumY / sn);
										float azU = (float) (staticUpSumZ / sn);
										mountUpPhone[0] = axU; mountUpPhone[1] = ayU; mountUpPhone[2] = azU;
										zeroUpPhone[0] = axU; zeroUpPhone[1] = ayU; zeroUpPhone[2] = azU;
										hasMountUp = true;
										hasZeroUp = true;
										mountStaticLocked = true;
										phoneDisturbed = false;
										remountExceedStartMs = 0L;
										curPitchDeg = 0.0;
										curRollDeg = 0.0;
										imuModeCode = imuEnabled ? (mountYawLocked ? 2 : 1) : 0;
										Log.i("CockpitTelemetryEngine: [IMU] " + (moving ? "driving rolling" : "startup static-dwell") + " auto-zero locked (samples=" + staticUpSamples + ")");
									}
								}
							} else {
								staticRefUp[0] = ux; staticRefUp[1] = uy; staticRefUp[2] = uz;
								staticDwellStartMs = nowMs;
								staticUpSumX = ux; staticUpSumY = uy; staticUpSumZ = uz;
								staticUpSamples = 1;
							}
						}
						if (!mountStaticLocked) {
							if (!hasMountUp) { System.arraycopy(upPhone, 0, mountUpPhone, 0, 3); hasMountUp = true; }
							if (!hasZeroUp) { System.arraycopy(upPhone, 0, zeroUpPhone, 0, 3); hasZeroUp = true; }
							if (moving && hasZeroUp) {
								// Keep live Pitch/Roll responsive even while rolling-lock finishes!
								updatePitchAndRollLocked(ux, uy, uz);
							} else {
								curPitchDeg *= 0.7;
								curRollDeg *= 0.7;
							}
							fastPushDirty = true;
							return;
						}
					}

					// -----------------------------------------------------------------
					// PHASE B: v3.9.9 SUSTAINED SHOCK-IMMUNE RE-MOUNT DETECTOR
					// Prevents road bumps, potholes & steep 12-18 deg hills from EVER
					// falsely triggering re-mount and flattening Roll/Pitch!
					// -----------------------------------------------------------------
					double dotMount = clamp(ux * mountUpPhone[0] + uy * mountUpPhone[1] + uz * mountUpPhone[2], -1.0, 1.0);
					double tiltDiffDeg = Math.toDegrees(Math.acos(dotMount));
					boolean drivingNow = liveSpeedKmh >= 5.0;
					double remountDegThresh = drivingNow ? 28.0 : 20.0;
					long remountDurThreshMs = (tiltDiffDeg > 45.0) ? 550L : (drivingNow ? 1600L : 750L);
					if (tiltDiffDeg > remountDegThresh) {
						if (remountExceedStartMs == 0L) {
							remountExceedStartMs = nowMs;
						} else if ((nowMs - remountExceedStartMs) >= remountDurThreshMs) {
							phoneDisturbed = true;
							disturbedUntilMs = nowMs + 1200L;
							stableSinceMs = 0L;
							remountExceedStartMs = 0L;
							mountStaticLocked = false;
							hasStaticRefUp = false;
							staticDwellStartMs = 0L;
							staticUpSamples = 0;
							if (tiltDiffDeg > 25.0) {
								mountYawLocked = false;
								yawSinSum = 0.0; yawCosSum = 0.0; yawAlignSamples = 0;
							}
							biasLonG = 0.0; biasLatG = 0.0;
							imuModeCode = 1;
							Log.i("CockpitTelemetryEngine: [IMU] sustained phone re-mount detected (" + String.format(Locale.US, "%.1f", tiltDiffDeg) + " deg) -> re-running auto-zero");
							return;
						}
					} else {
						remountExceedStartMs = 0L;
					}

					// Keep mountUpPhone anchored closely to zeroUpPhone so hills/curves don't create fake divergence
					mountUpPhone[0] = mountUpPhone[0] * 0.985f + zeroUpPhone[0] * 0.015f;
					mountUpPhone[1] = mountUpPhone[1] * 0.985f + zeroUpPhone[1] * 0.015f;
					mountUpPhone[2] = mountUpPhone[2] * 0.985f + zeroUpPhone[2] * 0.015f;
					float mn = (float) Math.sqrt(mountUpPhone[0]*mountUpPhone[0] + mountUpPhone[1]*mountUpPhone[1] + mountUpPhone[2]*mountUpPhone[2]);
					if (mn > 0.01f) { mountUpPhone[0] /= mn; mountUpPhone[1] /= mn; mountUpPhone[2] /= mn; }

					// -----------------------------------------------------------------
					// PHASE C: CONTINUOUS ADAPTIVE AUTO-ZEROING (ZUPT + MICRO-SHIFT + STRAIGHT CRUISE)
					// Eliminates permanent roll/pitch from tilted mount slip or sloped driveway!
					// -----------------------------------------------------------------
					double dotZero = clamp(ux * zeroUpPhone[0] + uy * zeroUpPhone[1] + uz * zeroUpPhone[2], -1.0, 1.0);
					double zeroDiffDeg = Math.toDegrees(Math.acos(dotZero));
					boolean gpsFresh = gpsFusionEnabled && gpsLive && (nowMs - lastGpsKinMs) <= 4500L && lastAccuracy <= 38f;
					boolean gpsStraight = !gpsFresh || (Math.abs(latestGpsYawRateRadSec) < 0.025 && Math.abs(latestGpsLonG) < 0.055);
					boolean gpsFlatRoad = !gpsFresh || (Math.abs(latestGpsGradeDeg) < 1.6 && Math.abs(latestGpsClimbMpm) < 5.0);
					boolean isParkedSteady = (liveSpeedKmh < 1.5 && (!hasHwGyro || latestGyroMagRadSec < 0.055) && latestLinAccMagMs2 < 0.45);
					boolean roadCalm = (nowMs - lastRoadShockMs) > 1200L && latestLinAccMagMs2 < 1.45;
					boolean isStraightCruise = (liveSpeedKmh >= 18.0 && roadCalm && Math.abs(yawRateRadSec) < 0.024
							&& Math.abs(curLonG) < 0.060 && Math.abs(curLatG) < 0.060 && gpsStraight);

					if (isParkedSteady && zeroDiffDeg < 11.5) {
						// Smart Micro-Shift / Parked Level Re-Zero:
						// If resting offset is 1.5..11.5 deg and stays calm for cfgMicroShiftMs, smoothly zero it!
						if (zeroDiffDeg >= 1.5) {
							if (!microShiftPending) {
								microShiftPending = true;
								microShiftStartMs = nowMs;
								microShiftSumX = ux; microShiftSumY = uy; microShiftSumZ = uz;
								microShiftSamples = 1;
							} else {
								microShiftSumX += ux; microShiftSumY += uy; microShiftSumZ += uz;
								microShiftSamples++;
								int minShiftSamples = Math.max(5, (int) Math.round(cfgMicroShiftMs / 200.0));
								if ((nowMs - microShiftStartMs) >= cfgMicroShiftMs && microShiftSamples >= minShiftSamples) {
									double msn = Math.sqrt(microShiftSumX*microShiftSumX + microShiftSumY*microShiftSumY + microShiftSumZ*microShiftSumZ);
									if (msn > 0.01) {
										// Smoothly blend zeroUpPhone toward the settled resting orientation
										float tx = (float) (microShiftSumX / msn);
										float ty = (float) (microShiftSumY / msn);
										float tz = (float) (microShiftSumZ / msn);
										zeroUpPhone[0] = zeroUpPhone[0] * 0.72f + tx * 0.28f;
										zeroUpPhone[1] = zeroUpPhone[1] * 0.72f + ty * 0.28f;
										zeroUpPhone[2] = zeroUpPhone[2] * 0.72f + tz * 0.28f;
										float zn = (float) Math.sqrt(zeroUpPhone[0]*zeroUpPhone[0] + zeroUpPhone[1]*zeroUpPhone[1] + zeroUpPhone[2]*zeroUpPhone[2]);
										if (zn > 0.01f) { zeroUpPhone[0] /= zn; zeroUpPhone[1] /= zn; zeroUpPhone[2] /= zn; }
									}
								}
							}
						} else {
							microShiftPending = false;
							microShiftSamples = 0;
							// Sub-1.5 deg fine ZUPT trim
							zeroUpPhone[0] = zeroUpPhone[0] * 0.985f + ux * 0.015f;
							zeroUpPhone[1] = zeroUpPhone[1] * 0.985f + uy * 0.015f;
							zeroUpPhone[2] = zeroUpPhone[2] * 0.985f + uz * 0.015f;
							float zn = (float) Math.sqrt(zeroUpPhone[0]*zeroUpPhone[0] + zeroUpPhone[1]*zeroUpPhone[1] + zeroUpPhone[2]*zeroUpPhone[2]);
							if (zn > 0.01f) { zeroUpPhone[0] /= zn; zeroUpPhone[1] /= zn; zeroUpPhone[2] /= zn; }
						}
					} else {
						microShiftPending = false;
						microShiftSamples = 0;
						if (isStraightCruise && zeroDiffDeg < 12.0) {
							// v3.9.8 Hill-Aware Straight-Cruise Level Observer:
							// Uses separate Roll & Pitch time constants + GPS road grade so real climbs are NEVER zeroed out!
							double dtCruise = (lastSteadyCruiseNs > 0L) ? clamp((tsNs - lastSteadyCruiseNs) * 1e-9, 0.005, 0.12) : 0.02;
							lastSteadyCruiseNs = tsNs;
							computeHorizontalBasisInto(zeroUpPhone, scratchBasis);
							double[] bZ = scratchBasis;
							double cY = Math.cos(mountYawRad), sY = Math.sin(mountYawRad);
							double fx = bZ[0] * cY + bZ[3] * sY;
							double fy = bZ[1] * cY + bZ[4] * sY;
							double fz = bZ[2] * cY + bZ[5] * sY;
							double rx = -bZ[0] * sY + bZ[3] * cY;
							double ry = -bZ[1] * sY + bZ[4] * cY;
							double rz = -bZ[2] * sY + bZ[5] * cY;

							double dux = ux - zeroUpPhone[0];
							double duy = uy - zeroUpPhone[1];
							double duz = uz - zeroUpPhone[2];
							double errPitchComp = dux * fx + duy * fy + duz * fz;
							double errRollComp  = dux * rx + duy * ry + duz * rz;

							double aRoll = 1.0 - Math.exp(-dtCruise / Math.max(3.0, cfgCruiseRollTauSec));
							double aPitch = (gpsFlatRoad && Math.abs(climbRateMpm) < 4.5)
									? (1.0 - Math.exp(-dtCruise / Math.max(4.0, cfgCruisePitchTauSec)))
									: 0.0; // Real uphill/downhill detected by GPS/Baro -> preserve true pitch!

							zeroUpPhone[0] += (float) (errRollComp * aRoll * rx + errPitchComp * aPitch * fx);
							zeroUpPhone[1] += (float) (errRollComp * aRoll * ry + errPitchComp * aPitch * fy);
							zeroUpPhone[2] += (float) (errRollComp * aRoll * rz + errPitchComp * aPitch * fz);
							float zn = (float) Math.sqrt(zeroUpPhone[0]*zeroUpPhone[0] + zeroUpPhone[1]*zeroUpPhone[1] + zeroUpPhone[2]*zeroUpPhone[2]);
							if (zn > 0.01f) { zeroUpPhone[0] /= zn; zeroUpPhone[1] /= zn; zeroUpPhone[2] /= zn; }
						} else {
							lastSteadyCruiseNs = 0L;
						}
					}

					updatePitchAndRollLocked(ux, uy, uz);
					fastPushDirty = true;
				}
			} catch (Exception ignored) {
			}
			return;
		}

		if ((type == Sensor.TYPE_LINEAR_ACCELERATION || type == Sensor.TYPE_ACCELEROMETER) && event.values.length >= 3) {
			float ax, ay, az;
			if (type == Sensor.TYPE_LINEAR_ACCELERATION) {
				ax = event.values[0]; ay = event.values[1]; az = event.values[2];
			} else {
				if (hasHwLinAcc) return;
				final float alpha = 0.88f;
				gravEst[0] = alpha * gravEst[0] + (1f - alpha) * event.values[0];
				gravEst[1] = alpha * gravEst[1] + (1f - alpha) * event.values[1];
				gravEst[2] = alpha * gravEst[2] + (1f - alpha) * event.values[2];
				ax = event.values[0] - gravEst[0];
				ay = event.values[1] - gravEst[1];
				az = event.values[2] - gravEst[2];
			}

			long tsNs = event.timestamp;
			synchronized (lock) {
				if (!imuEnabled || !hasUpPhone) return;
				double dt = (lastLinAccNs > 0L) ? clamp((tsNs - lastLinAccNs) * 1e-9, 0.004, 0.12) : 0.02;
				lastLinAccNs = tsNs;
				double aMag = Math.sqrt(ax * ax + ay * ay + az * az);
				latestLinAccMagMs2 = latestLinAccMagMs2 * 0.72 + aMag * 0.28;

				// Project linear acceleration into true horizontal plane perpendicular to calibrated gravity axis
				float[] refUp = hasZeroUp ? zeroUpPhone : upPhone;
				computeHorizontalBasisInto(refUp, scratchBasis);
				double[] basis = scratchBasis;
				double aFwd0 = ax * basis[0] + ay * basis[1] + az * basis[2];
				double aRight0 = ax * basis[3] + ay * basis[4] + az * basis[5];
				double aUp = ax * refUp[0] + ay * refUp[1] + az * refUp[2];
				latestVertShockMs2 = Math.abs(aUp);
				if (latestVertShockMs2 > 5.5 || aMag > 7.5) {
					lastRoadShockMs = nowMs;
				}

				double alphaRaw = 1.0 - Math.exp(-dt / 0.075);
				rawHorizFwd0 += (aFwd0 - rawHorizFwd0) * alphaRaw;
				rawHorizRight0 += (aRight0 - rawHorizRight0) * alphaRaw;

				if (!phoneDisturbed && mountStaticLocked) {
					double vSq = (liveSpeedKmh < 1.5) ? 0.0 : Math.min(25.0, aUp * aUp);
					double alphaRms = 1.0 - Math.exp(-dt / 0.22);
					vertRmsSq += (vSq - vertRmsSq) * alphaRms;
					double rms = Math.sqrt(Math.max(0.0, vertRmsSq));
					curRoughness = clamp((rms / 3.2) * 100.0, 0.0, 100.0);
				}

				if (phoneDisturbed || !mountStaticLocked) {
					imuModeCode = phoneDisturbed ? 0 : 1;
					return;
				}

				if (mountYawLocked) {
					imuModeCode = 2;
					double c = Math.cos(mountYawRad);
					double s = Math.sin(mountYawRad);
					double rawLonG = clamp((rawHorizFwd0 * c + rawHorizRight0 * s) / 9.81, -1.10, 1.10);
					double rawLatG = clamp((-rawHorizFwd0 * s + rawHorizRight0 * c) / 9.81, -1.10, 1.10);

					boolean isStationary = (liveSpeedKmh < 1.5 && Math.abs(yawRateRadSec) < 0.045);
					boolean gpsKinFresh = gpsFusionEnabled && gpsLive && (nowMs - lastGpsKinMs) <= 3500L && lastAccuracy <= 38f;
					if (isStationary && Math.abs(rawLonG) < 0.22 && Math.abs(rawLatG) < 0.22) {
						double bAlpha = 1.0 - Math.exp(-dt / 1.1);
						biasLonG += (rawLonG - biasLonG) * bAlpha;
						biasLatG += (rawLatG - biasLatG) * bAlpha;
					} else if (gpsKinFresh && liveSpeedKmh >= 12.0 && Math.abs(latestGpsLonG) < 0.045 && Math.abs(latestGpsYawRateRadSec) < 0.025) {
						// v3.9.8 GPS-Anchored Accel/Brake & Lat-G Bias Trim:
						// Cancels mount-pitch gravity bleed on hills so steady 60 km/h uphill reads 0.00 G!
						double cAlpha = 1.0 - Math.exp(-dt / Math.max(3.0, cfgCruiseGBiasTauSec));
						biasLonG += ((rawLonG - latestGpsLonG) - biasLonG) * cAlpha;
						biasLatG += ((rawLatG - latestGpsLatG) - biasLatG) * cAlpha;
					} else if (liveSpeedKmh >= 15.0 && Math.abs(yawRateRadSec) < 0.018 && Math.abs(rawLonG - biasLonG) < 0.055 && Math.abs(rawLatG - biasLatG) < 0.055) {
						double cAlpha = 1.0 - Math.exp(-dt / Math.max(3.0, cfgCruiseGBiasTauSec));
						biasLonG += (rawLonG - biasLonG) * cAlpha;
						biasLatG += (rawLatG - biasLatG) * cAlpha;
					}
					biasLonG = clamp(biasLonG, -0.30, 0.30);
					biasLatG = clamp(biasLatG, -0.30, 0.30);

					double lonG = clamp(rawLonG - biasLonG, -0.95, 0.95);
					double latG = clamp(rawLatG - biasLatG, -0.95, 0.95);

					// v3.9.8 Tightly-Coupled GPS + Gyro + Accel Complementary Fusion:
					// Fast 50 Hz IMU transients + zero-drift GPS ground-truth trajectory!
					if (gpsKinFresh && liveSpeedKmh >= 8.0) {
						double wGpsLon = clamp((liveSpeedKmh - 6.0) / 30.0, 0.0, 0.28);
						lonG = lonG * (1.0 - wGpsLon) + latestGpsLonG * wGpsLon;
						double vMs = liveSpeedKmh / 3.6;
						double kinLatG = hasHwGyro
								? clamp(((vMs * yawRateRadSec) / 9.81) * 0.65 + latestGpsLatG * 0.35, -0.95, 0.95)
								: latestGpsLatG;
						double wKin = clamp((liveSpeedKmh - 8.0) / 32.0, 0.0, 0.45);
						latG = latG * (1.0 - wKin) + kinLatG * wKin;
					} else if (hasHwGyro && liveSpeedKmh >= 8.0) {
						double vMs = liveSpeedKmh / 3.6;
						double kinLatG = clamp((vMs * yawRateRadSec) / 9.81, -0.95, 0.95);
						double wKin = clamp((liveSpeedKmh - 8.0) / 32.0, 0.0, 0.42);
						latG = latG * (1.0 - wKin) + kinLatG * wKin;
					}

					double gAlpha = 1.0 - Math.exp(-dt / 0.09);
					curLonG += (lonG - curLonG) * gAlpha;
					curLatG += (latG - curLatG) * gAlpha;
					if (isStationary) {
						double zDecay = Math.exp(-dt / 0.40);
						curLonG *= zDecay;
						curLatG *= zDecay;
					}
					curTotalG = Math.sqrt(curLatG * curLatG + curLonG * curLonG);

					if (liveSpeedKmh >= 5.0 && curTotalG > peakG && curTotalG <= 1.25) {
						peakG = Math.round(curTotalG * 100.0) / 100.0;
					}
					if (liveSpeedKmh >= 10.0) {
						if (curLonG <= -0.38 && (nowMs - lastHarshBrakeMs) > 3000L) {
							harshBrakeCount++;
							lastHarshBrakeMs = nowMs;
						} else if (curLonG >= 0.32 && (nowMs - lastHardAccelMs) > 3000L) {
							hardAccelCount++;
							lastHardAccelMs = nowMs;
						}
					}
					if (perfStateCode == 1 && curLonG >= 0.12 && liveSpeedKmh >= 1.0) {
						perfStateCode = 2;
						perfStartMs = nowMs;
						perf060Sec = 0.0;
						perf0100Sec = 0.0;
						perfElapsedSec = 0.0;
					}
					fastPushDirty = true;
				} else {
					imuModeCode = 1;
				}
			}
		}
	}

	private void updatePitchAndRollLocked(float ux, float uy, float uz) {
		computeHorizontalBasisInto(zeroUpPhone, scratchBasis);
		double[] basis = scratchBasis;
		double c = Math.cos(mountYawRad);
		double s = Math.sin(mountYawRad);
		double fx = basis[0] * c + basis[3] * s;
		double fy = basis[1] * c + basis[4] * s;
		double fz = basis[2] * c + basis[5] * s;
		double rx = -basis[0] * s + basis[3] * c;
		double ry = -basis[1] * s + basis[4] * c;
		double rz = -basis[2] * s + basis[5] * c;

		double sinPitch = clamp(ux * fx + uy * fy + uz * fz, -0.5, 0.5);
		double sinRoll = clamp(ux * rx + uy * ry + uz * rz, -0.5, 0.5);
		double rawPitch = clamp(Math.toDegrees(Math.asin(sinPitch)), -30.0, 30.0);
		double rawRoll = clamp(Math.toDegrees(Math.asin(sinRoll)), -30.0, 30.0);
		// Dynamic-G & Pothole Shock Decoupling: lower gravity blend during strong cornering/braking/bumps so shocks never kick horizon!
		boolean inRoadShock = (System.currentTimeMillis() - lastRoadShockMs) < 450L;
		boolean highDynG = (curTotalG > 0.14 || Math.abs(yawRateRadSec) > 0.09);
		double gBlend = inRoadShock ? 0.015 : (hasHwGyro ? (highDynG ? 0.03 : 0.12) : (highDynG ? 0.06 : 0.20));
		double fusedPitchTarget = rawPitch;
		if (gpsFusionEnabled && gpsLive && liveSpeedKmh >= 15.0 && lastAccuracy <= 32f
				&& (System.currentTimeMillis() - lastGpsKinMs) <= 4500L && Math.abs(latestGpsGradeDeg) >= 1.2) {
			// Blend GPS/Baro true road slope into pitch target so real hills stay accurate
			fusedPitchTarget = rawPitch * 0.78 + clamp(latestGpsGradeDeg, -30.0, 30.0) * 0.22;
		}
		curPitchDeg = clamp(curPitchDeg * (1.0 - gBlend) + fusedPitchTarget * gBlend, -30.0, 30.0);
		curRollDeg = clamp(curRollDeg * (1.0 - gBlend) + rawRoll * gBlend, -30.0, 30.0);
	}

	private static void computeHorizontalBasisInto(@NonNull float[] up, @NonNull double[] out) {
		double ux = up[0], uy = up[1], uz = up[2];
		double rx = 0.0, ry = (Math.abs(uy) < 0.85) ? 1.0 : 0.0, rz = (Math.abs(uy) < 0.85) ? 0.0 : -1.0;
		double dot = rx * ux + ry * uy + rz * uz;
		double fx = rx - dot * ux;
		double fy = ry - dot * uy;
		double fz = rz - dot * uz;
		double fn = Math.sqrt(fx * fx + fy * fy + fz * fz);
		if (fn < 1e-4) { fx = 1.0; fy = 0.0; fz = 0.0; fn = 1.0; }
		fx /= fn; fy /= fn; fz /= fn;
		out[0] = fx;
		out[1] = fy;
		out[2] = fz;
		out[3] = fy * uz - fz * uy;
		out[4] = fz * ux - fx * uz;
		out[5] = fx * uy - fy * ux;
	}

	private static double clamp(double v, double lo, double hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	@SuppressLint("MissingPermission")
	private boolean registerProviderSafe(@NonNull LocationManager lm, @NonNull String provider, long intervalMs) {
		try {
			if (lm.getProvider(provider) == null) return false;
			lm.requestLocationUpdates(
					provider,
					intervalMs,
					GPS_MIN_DISTANCE_M,
					locationListener,
					sensorThread.getLooper());
			return true;
		} catch (SecurityException | IllegalArgumentException ex) {
			Log.d(ex, "CockpitTelemetryEngine: provider unavailable: ", provider);
			return false;
		}
	}

	private boolean hasPermission(@NonNull String perm) {
		return ContextCompat.checkSelfPermission(appCtx, perm) == PackageManager.PERMISSION_GRANTED;
	}

	@SuppressLint("MissingPermission")
	@Nullable
	private Location getBestLastKnownLocation(@NonNull LocationManager lm, boolean fine) {
		Location best = null;
		List<String> list = new ArrayList<>(4);
		if (fine) list.add(LocationManager.GPS_PROVIDER);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) list.add(LocationManager.FUSED_PROVIDER);
		list.add(LocationManager.NETWORK_PROVIDER);
		list.add(LocationManager.PASSIVE_PROVIDER);
		String[] providers = list.toArray(new String[0]);
		for (String p : providers) {
			try {
				Location l = lm.getLastKnownLocation(p);
				if (l != null && (best == null || l.getTime() > best.getTime())) {
					best = l;
				}
			} catch (Exception ignored) {
			}
		}
		return best;
	}

	// =========================================================================
	// 1 Hz Watchdog & 3-Stage Automotive Telematics Trip State Machine
	// =========================================================================

	private void onOneSecondTick() {
		long nowMs = System.currentTimeMillis();
		boolean changed = false;
		synchronized (lock) {
			if (gpsLive && (lastSpeedKmh > 0 || liveSpeedKmh > 0) && (nowMs - lastFixWallMs) > GPS_STALE_MS) {
				lastSpeedKmh = 0.0;
				liveSpeedKmh = 0.0;
				smoothSpeedKmh = smoothSpeedKmh * 0.4;
				if (smoothSpeedKmh < 1.5) smoothSpeedKmh = 0.0;
				fastPushDirty = true;
				changed = true;
			}
			if ("idle".equals(tripState) && liveSpeedKmh < 1.8) {
				if (parkedIdleSinceMs == 0L) parkedIdleSinceMs = nowMs;
			} else {
				parkedIdleSinceMs = 0L;
			}
			if ("driving".equals(tripState)) {
				boolean isUrbanJam = (tripJamCount >= 2)
						|| (tripSec >= 120.0 && (tripKm / Math.max(0.03, tripSec / 3600.0)) < 22.0);
				double baseDwell = clamp(cfgTripDwellSec, 60.0, 1800.0);
				double dwellLimitSec = isUrbanJam ? (baseDwell + 60.0) : baseDwell;
				if (lastSpeedKmh < 3.0) {
					tripJamDwell = true;
					if (dwellStartMs == 0L) {
						dwellStartMs = nowMs;
						dwellAnchorLat = lastLat;
						dwellAnchorLon = lastLon;
						hasDwellAnchor = true;
					}
					if (!tripParkedFlushed) {
						tripParkedFlushed = true;
						checkpointActiveTripLocked(true);
					}
					if ((nowMs - lastFixWallMs) > 1500L) {
						tripIdleSec += 1.0;
						changed = true;
					}
					if (tripIdleSec >= dwellLimitSec) {
						if (tripKm >= 0.15 && tripSec >= 15.0) {
							finalizeActiveTripLocked(true);
						} else {
							resetTripLocked(lastLat, lastLon, cachedPlaceName);
						}
						changed = true;
					}
				} else {
					tripParkedFlushed = false;
					tripJamDwell = false;
					checkpointActiveTripLocked(false);
				}
			} else if ("arming".equals(tripState) && (nowMs - lastFixWallMs) > 20_000L) {
				resetTripLocked(lastLat, lastLon, cachedPlaceName);
				changed = true;
			}
		}
		if (locationUpdatesActive) {
			boolean needGps;
			synchronized (lock) {
				needGps = shouldRunLocationLocked();
			}
			if (!needGps) {
				pauseLocationForPhoneIdleInternal();
			} else {
				updateAdaptiveLocationRateInternal();
			}
			syncSensorRegistrationInternal();
		}
		if (changed) {
			notifyListenerIfVisible();
			pushCarWidgetTelemetryIfActive(true);
		}
	}

	private void pushCarWidgetTelemetryIfActive(boolean force) {
		if (!PermataCarWidgetProvider.hasActiveWidgets(appCtx)) return;
		double spd;
		double km;
		double sec;
		String state;
		String place;
		synchronized (lock) {
			spd = liveSpeedKmh;
			km = tripKm;
			sec = tripSec;
			state = tripState;
			place = cachedPlaceName;
		}
		PermataCarWidgetProvider.pushTelemetry(appCtx, spd, km, sec, state, place, force);
	}

	private static double bearingBetweenDeg(double lat1, double lon1, double lat2, double lon2) {
		double p1 = Math.toRadians(lat1);
		double p2 = Math.toRadians(lat2);
		double dl = Math.toRadians(lon2 - lon1);
		double y = Math.sin(dl) * Math.cos(p2);
		double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
		return wrap360(Math.toDegrees(Math.atan2(y, x)));
	}

	private void handleLocationFix(@NonNull Location loc, boolean isSeed) {
		long nowMs = System.currentTimeMillis();
		synchronized (lock) {
			Location prev = this.lastLocation;
			if (!isSeed && prev != null
					&& LocationManager.GPS_PROVIDER.equals(prev.getProvider())
					&& !LocationManager.GPS_PROVIDER.equals(loc.getProvider())
					&& (loc.getTime() - prev.getTime()) < 5000L) {
				return;
			}

			double dtSec = (!isSeed && lastFixWallMs > 0L)
					? Math.max(0.25, Math.min(3600.0, (nowMs - lastFixWallMs) / 1000.0))
					: 1.0;

			double rawLat = loc.getLatitude();
			double rawLon = loc.getLongitude();
			float acc = loc.hasAccuracy() ? loc.getAccuracy() : 999f;
			double rawSpeed = loc.hasSpeed() ? Math.max(0.0, loc.getSpeed() * 3.6) : 0.0;

			// v3.9.6/CTE-v4.4: Stale-Gap Trip Splitting — aligned with configured trip dwell so brief AA reconnects stay stitched
			double staleGapSec = Math.max(240.0, clamp(cfgTripDwellSec, 60.0, 1800.0));
			if (!isSeed && "driving".equals(tripState) && hasLastTripCoord && dtSec > staleGapSec) {
				double gapDistKm = haversineKm(lastTripLat, lastTripLon, rawLat, rawLon);
				if (gapDistKm > 0.50) {
					if (tripKm >= 0.15 && tripSec >= 15.0) {
						finalizeActiveTripLocked(true);
					} else {
						resetTripLocked(rawLat, rawLon, cachedPlaceName);
					}
					hasKalmanPos = false;
					hasPendingJump = false;
				}
			}

			double dtClamped = Math.max(0.30, Math.min(30.0, dtSec));
			double dKmRaw = hasLastTripCoord ? haversineKm(lastTripLat, lastTripLon, rawLat, rawLon) : 0.0;
			double impliedKmh = dtClamped > 0.0 ? (dKmRaw / (dtClamped / 3600.0)) : 0.0;

			// v3.9.6: Smart Kinematic Vehicle-Dynamics Plausibility Gate (Anti-Teleport)
			boolean isTeleportSpike = false;
			if (!isSeed && hasLastTripCoord) {
				double maxExpectedSpeed = Math.min(220.0, Math.max(Math.max(liveSpeedKmh, rawSpeed) + 38.0 * Math.min(dtClamped, 4.0) + 18.0, 45.0));
				double maxPhysDistKm = (maxExpectedSpeed / 3600.0) * dtClamped + Math.min(0.065, (acc * 1.35) / 1000.0);
				boolean speedJumpImpossible = (dKmRaw > maxPhysDistKm && dKmRaw > 0.045) || (impliedKmh > 220.0 && dKmRaw > 0.05);
				boolean stationaryTeleport = (rawSpeed < 3.5 && liveSpeedKmh < 5.0 && dKmRaw > 0.045 && dtClamped < 8.0);
				boolean poorDrivingAcc = ("driving".equals(tripState) && acc > 42f && dKmRaw > 0.025);

				boolean backwardBounce = false;
				if (dKmRaw >= 0.012 && dKmRaw < 0.22 && liveSpeedKmh >= 14.0 && lastAcceptedStepBearing >= 0.0 && dtClamped < 6.0) {
					double stepBrg = bearingBetweenDeg(lastTripLat, lastTripLon, rawLat, rawLon);
					double brgDiff = Math.abs(wrap180(stepBrg - lastAcceptedStepBearing));
					if (brgDiff > 115.0) {
						backwardBounce = true;
					}
				}

				if (speedJumpImpossible || stationaryTeleport || poorDrivingAcc || backwardBounce) {
					if (hasPendingJump && (nowMs - pendingJumpMs) <= 8000L && acc <= 38f) {
						double dFromPending = haversineKm(pendingJumpLat, pendingJumpLon, rawLat, rawLon);
						double dtPend = Math.max(0.4, (nowMs - pendingJumpMs) / 1000.0);
						double vPend = dFromPending / (dtPend / 3600.0);
						if (dFromPending <= 0.40 && vPend <= 200.0) {
							isTeleportSpike = false;
							hasPendingJump = false;
							hasKalmanPos = false;
						} else {
							isTeleportSpike = true;
						}
					} else {
						isTeleportSpike = true;
						if (acc <= 50f && dKmRaw < 5.0) {
							hasPendingJump = true;
							pendingJumpLat = rawLat;
							pendingJumpLon = rawLon;
							pendingJumpMs = nowMs;
						}
					}
				} else {
					hasPendingJump = false;
				}
			}

			if (!isSeed) lastFixWallMs = nowMs;

			// 2D Accuracy-Weighted Constant-Velocity Kalman Position Filter
			double lat = rawLat;
			double lon = rawLon;
			if (!isTeleportSpike && acc <= 48f) {
				if (!hasKalmanPos || isSeed || dtSec > 15.0) {
					kfLat = rawLat;
					kfLon = rawLon;
					kfVelLat = 0.0;
					kfVelLon = 0.0;
					kfVarM2 = Math.max(25.0, acc * acc);
					hasKalmanPos = true;
				} else {
					double predLat = kfLat + kfVelLat * dtClamped;
					double predLon = kfLon + kfVelLon * dtClamped;
					double qProc = Math.max(4.0, (liveSpeedKmh * 0.28) * dtClamped);
					kfVarM2 += qProc * qProc;
					double rMeas = Math.max(16.0, acc * acc);
					double gain = clamp(kfVarM2 / (kfVarM2 + rMeas), 0.18, 0.92);
					double newLat = predLat + gain * (rawLat - predLat);
					double newLon = predLon + gain * (rawLon - predLon);
					kfVelLat = kfVelLat * 0.55 + ((newLat - kfLat) / dtClamped) * 0.45;
					kfVelLon = kfVelLon * 0.55 + ((newLon - kfLon) / dtClamped) * 0.45;
					kfLat = newLat;
					kfLon = newLon;
					kfVarM2 = (1.0 - gain) * kfVarM2;
					lat = kfLat;
					lon = kfLon;
				}
			} else if (isTeleportSpike && hasLastTripCoord) {
				lat = lastTripLat;
				lon = lastTripLon;
			}

			double dKmClean = (!isSeed && !isTeleportSpike && hasLastTripCoord)
					? haversineKm(lastTripLat, lastTripLon, lat, lon) : 0.0;
			double impliedCleanKmh = dtClamped > 0.0 ? (dKmClean / (dtClamped / 3600.0)) : 0.0;

			// 1) ZERO-LAG SMOOTH LIVE SPEED for Cockpit Speedometer
			double rawLive = isTeleportSpike
					? liveSpeedKmh
					: (rawSpeed >= 0.5 ? rawSpeed : (acc <= 38f && dKmClean >= 0.005 && impliedCleanKmh <= 220.0 ? impliedCleanKmh : 0.0));
			if (rawLive < 0.5) rawLive = 0.0;
			liveSpeedKmh = isSeed ? rawLive : (liveSpeedKmh * 0.22 + rawLive * 0.78);
			if (liveSpeedKmh < 0.5) liveSpeedKmh = 0.0;

			// 2) DRIFT-PROOF SMOOTHED SPEED for 3-Stage Trip Logger
			double effSpeed = isTeleportSpike
					? smoothSpeedKmh
					: (rawSpeed >= 1.5 ? rawSpeed : (acc <= 36f && dKmClean >= 0.010 && impliedCleanKmh <= 220.0 ? impliedCleanKmh : 0.0));
			double cleanSpeed = effSpeed < 1.5 ? 0.0 : effSpeed;
			smoothSpeedKmh = isSeed ? cleanSpeed : (smoothSpeedKmh * 0.42 + cleanSpeed * 0.58);
			double smSpeed = smoothSpeedKmh;
			boolean validStep = !isSeed && !isTeleportSpike && hasLastTripCoord
					&& acc <= 42f && dKmClean >= 0.004 && dKmClean <= 2.0 && impliedCleanKmh <= 220.0;

			// 3) Smart Vehicle-Dynamics G-Force & Wahba 2D Procrustes Mount Auto-Alignment
			if (!isSeed && dtClamped >= 0.25) {
				double gpsCourse = (loc.hasBearing() && liveSpeedKmh >= 5.0 && acc <= 40f) ? loc.getBearing() : lastHeading;
				double dSpdMs = ((liveSpeedKmh - prevGSpeedKmh) / 3.6) / dtClamped;
				double dHdgDeg = wrap180(gpsCourse - prevGHeading);
				double gpsYawRateRad = Math.toRadians(dHdgDeg / dtClamped);
				double effYawRate = (hasHwGyro && !phoneDisturbed) ? yawRateRadSec : gpsYawRateRad;

				double vMs = liveSpeedKmh / 3.6;
				double refLonMs2 = clamp(dSpdMs, -10.5, 10.5);
				double refLatMs2 = clamp(vMs * effYawRate, -10.5, 10.5);
				double gpsOnlyLatMs2 = clamp(vMs * gpsYawRateRad, -10.5, 10.5);
				double gpsLonG = clamp(refLonMs2 / 9.81, -0.95, 0.95);
				double gpsLatG = clamp(refLatMs2 / 9.81, -0.95, 0.95);

				// v3.9.8: Store filtered GPS-only kinematic ground truth for continuous GPS+IMU fusion
				if (!isTeleportSpike && acc <= 38f) {
					latestGpsLonG = latestGpsLonG * 0.45 + gpsLonG * 0.55;
					latestGpsLatG = latestGpsLatG * 0.45 + clamp(gpsOnlyLatMs2 / 9.81, -0.95, 0.95) * 0.55;
					latestGpsYawRateRadSec = latestGpsYawRateRadSec * 0.45 + gpsYawRateRad * 0.55;
					lastGpsKinMs = nowMs;
				}

				double refMag = Math.hypot(refLonMs2, refLatMs2);
				if (imuEnabled && hasUpPhone && !phoneDisturbed && !isTeleportSpike
						&& liveSpeedKmh >= 10.0 && acc <= 35f && refMag >= 0.72) {
					double measMag = Math.hypot(rawHorizFwd0, rawHorizRight0);
					if (measMag >= 0.60 && measMag <= 14.0) {
						double cross = refLonMs2 * rawHorizRight0 - refLatMs2 * rawHorizFwd0;
						double dot = refLonMs2 * rawHorizFwd0 + refLatMs2 * rawHorizRight0;
						double obsYaw = Math.atan2(cross, dot);
						double wObs = clamp(refMag / 2.2, 0.4, 2.2);
						yawSinSum = yawSinSum * 0.86 + Math.sin(obsYaw) * wObs;
						yawCosSum = yawCosSum * 0.86 + Math.cos(obsYaw) * wObs;
						yawAlignSamples++;
						if (yawAlignSamples >= 3) {
							mountYawRad = Math.atan2(yawSinSum, yawCosSum);
							if (!mountYawLocked) {
								mountYawLocked = true;
								imuModeCode = 2;
								Log.i("CockpitTelemetryEngine: [IMU] 3D Wahba mount-yaw locked (" + String.format(Locale.US, "%.1f", Math.toDegrees(mountYawRad)) + " deg)");
							}
							if (yawAlignSamples <= 6 || (yawAlignSamples % 8 == 0)) {
								prefs.edit()
										.putLong(KEY_IMU_YAW_RAD, Double.doubleToRawLongBits(mountYawRad))
										.putBoolean(KEY_IMU_YAW_LOCKED, true)
										.apply();
							}
						}
					}
				}

				if (imuModeCode != 2) {
					curLatG = curLatG * 0.45 + gpsLatG * 0.55;
					curLonG = curLonG * 0.45 + gpsLonG * 0.55;
					curTotalG = Math.sqrt(curLatG * curLatG + curLonG * curLonG);
					if (curTotalG > peakG && curTotalG <= 1.25) peakG = Math.round(curTotalG * 100.0) / 100.0;
					if (liveSpeedKmh >= 10.0) {
						if (curLonG <= -0.38 && (nowMs - lastHarshBrakeMs) > 3000L) {
							harshBrakeCount++; lastHarshBrakeMs = nowMs;
						} else if (curLonG >= 0.32 && (nowMs - lastHardAccelMs) > 3000L) {
							hardAccelCount++; lastHardAccelMs = nowMs;
						}
					}
				}

				double activeG = curTotalG;
				if (liveSpeedKmh >= 10.0) {
					double deltaEco = activeG > 0.35 ? -0.6 : 0.14;
					ecoScore = clamp(ecoScore + deltaEco, 40.0, 100.0);
				}
				prevGSpeedKmh = liveSpeedKmh;
				prevGHeading = gpsCourse;

				if (liveSpeedKmh < 1.5) {
					if (perfStateCode != 1) {
						perfStateCode = 1;
						perfStartMs = 0L;
						perfElapsedSec = 0.0;
					}
				} else if (perfStateCode == 1 && liveSpeedKmh >= 2.5) {
					perfStateCode = 2;
					perfStartMs = nowMs - 250L;
					perf060Sec = 0.0;
					perf0100Sec = 0.0;
					perfElapsedSec = 0.25;
				} else if (perfStateCode == 2) {
					double el = Math.max(0.0, (nowMs - perfStartMs) / 1000.0);
					perfElapsedSec = el;
					if (perf060Sec <= 0.0 && liveSpeedKmh >= 60.0) {
						perf060Sec = Math.round(el * 10.0) / 10.0;
					}
					if (liveSpeedKmh >= 100.0) {
						perf0100Sec = Math.round(el * 10.0) / 10.0;
						if (perfBest0100Sec <= 0.0 || perf0100Sec < perfBest0100Sec) {
							perfBest0100Sec = perf0100Sec;
						}
						perfStateCode = 3;
					} else if (el > 45.0) {
						perfStateCode = 0;
					}
				}
			}

			String placeNow = (cachedPlaceName != null) ? cachedPlaceName : "";
			if (!isSeed && !isTeleportSpike && acc <= 42f && !"driving".equals(tripState)) {
				pushPreTripSampleLocked(lat, lon, cleanSpeed, placeNow, nowMs);
			}

			if (isSeed) {
				if ("idle".equals(tripState)) {
					lastStationaryLat = lat;
					lastStationaryLon = lon;
					lastStationaryPlace = placeNow;
					hasStationaryCoord = true;
					tripStartLat = lat;
					tripStartLon = lon;
					tripStartPlace = placeNow;
					hasTripStart = true;
					pushPreTripSampleLocked(lat, lon, 0.0, placeNow, nowMs);
				}
			} else if ("idle".equals(tripState)) {
				double armThreshold = carMode ? 10.0 : 14.0;
				if (smSpeed < 7.0 && acc <= 48f && !isTeleportSpike) {
					lastStationaryLat = lat;
					lastStationaryLon = lon;
					lastStationaryPlace = placeNow;
					hasStationaryCoord = true;
					tripStartLat = lat;
					tripStartLon = lon;
					tripStartPlace = placeNow;
					hasTripStart = true;
				} else if (smSpeed >= armThreshold && acc <= 45f && !isTeleportSpike) {
					enterArmingFromRingLocked(lat, lon, dKmClean, dtClamped, validStep, placeNow);
				}
			} else if ("arming".equals(tripState)) {
				if (validStep) {
					armKm += dKmClean;
					if (armPoints.isEmpty() || haversineKm(armPoints.get(armPoints.size() - 1)[0], armPoints.get(armPoints.size() - 1)[1], lat, lon) >= 0.030) {
						armPoints.add(new double[]{lat, lon});
					}
				}
				if (smSpeed >= (carMode ? 11.0 : 15.0)) {
					armSec += dtClamped;
					armLowSpeedSec = 0.0;
				} else if (smSpeed < 7.0) {
					armLowSpeedSec += dtClamped;
				}
				double dispKm = hasArmStart ? haversineKm(armStartLat, armStartLon, lat, lon) : 0.0;
				double effKm = Math.max(armKm, dispKm);
				boolean notDrift = dispKm >= 0.065 && (effKm <= 0.01 || (dispKm / effKm) >= 0.42);
				boolean confirmed = notDrift && (
						(smSpeed >= 26.0 && armSec >= 2.5 && dispKm >= 0.065) ||
						(smSpeed >= 18.0 && armSec >= 4.0 && dispKm >= 0.080) ||
						(carMode && smSpeed >= 15.0 && armSec >= 3.5 && dispKm >= 0.075) ||
						(carMode && armSec >= 12.0 && dispKm >= 0.140 && smSpeed >= 8.0)
				);

				if (confirmed) {
					tripState = "driving";
					sensorHandler.post(this::syncSensorRegistrationInternal);
					activeTripId = "tr_" + nowMs;
					tripStartLat = hasArmStart ? armStartLat : lat;
					tripStartLon = hasArmStart ? armStartLon : lon;
					tripStartPlace = !armStartPlace.isEmpty() ? armStartPlace : placeNow;
					hasTripStart = true;
					tripKm = Math.round(effKm * 1000.0) / 1000.0;
					tripSec = Math.max(4.0, armSec);
					tripIdleSec = 0.0;
					tripParkedFlushed = false;
					tripJamDwell = false;
					hasDwellAnchor = false;
					dwellStartMs = 0L;
					maxKmh = Math.max(maxKmh, cleanSpeed);
					tripPoints.clear();
					if (armPoints.size() >= 2) {
						tripPoints.addAll(armPoints);
					} else {
						tripPoints.add(new double[]{tripStartLat, tripStartLon});
						tripPoints.add(new double[]{lat, lon});
					}
					checkpointActiveTripLocked(true);
					Log.i("CockpitTelemetryEngine: [TRIP] confirmed active trip " + activeTripId + " from " + tripStartPlace);
				} else if (armLowSpeedSec >= 16.0) {
					resetTripLocked(lat, lon, placeNow);
				}
			} else if ("driving".equals(tripState)) {
				if (validStep) {
					tripKm += dKmClean;
					tripSec += dtClamped;
					double curveYaw = Math.max(Math.abs(yawRateRadSec), Math.abs(latestGpsYawRateRadSec));
					double minPtKm = (curveYaw > 0.12) ? 0.028 : 0.065;
					if (tripPoints.isEmpty() || haversineKm(tripPoints.get(tripPoints.size() - 1)[0], tripPoints.get(tripPoints.size() - 1)[1], lat, lon) >= minPtKm) {
						tripPoints.add(new double[]{lat, lon});
						if (tripPoints.size() > 140) {
							List<double[]> cleaned = sanitizeAndSimplifyPolyline(tripPoints, 64);
							tripPoints.clear();
							tripPoints.addAll(cleaned);
						}
					}
				}
				if (cleanSpeed > maxKmh) maxKmh = cleanSpeed;
				double dwellDispM = hasDwellAnchor ? (haversineKm(dwellAnchorLat, dwellAnchorLon, lat, lon) * 1000.0) : 0.0;
				if (smSpeed >= 6.0 || dwellDispM >= 25.0) {
					if (tripJamDwell && tripIdleSec >= 12.0) {
						tripJamCount++;
					}
					tripIdleSec = 0.0;
					tripJamDwell = false;
					tripParkedFlushed = false;
					hasDwellAnchor = false;
					dwellStartMs = 0L;
					checkpointActiveTripLocked(false);
				} else if (smSpeed < 3.0) {
					tripJamDwell = true;
					if (!hasDwellAnchor) {
						dwellAnchorLat = lat;
						dwellAnchorLon = lon;
						hasDwellAnchor = true;
						dwellStartMs = nowMs;
					}
					tripIdleSec += dtClamped;
					if (!tripParkedFlushed) {
						tripParkedFlushed = true;
						checkpointActiveTripLocked(true);
					}
				}
			}

			if (!isTeleportSpike && (acc <= 48f || !hasLastTripCoord)) {
				if (hasLastTripCoord && dKmClean >= 0.008 && liveSpeedKmh >= 6.0) {
					lastAcceptedStepBearing = bearingBetweenDeg(lastTripLat, lastTripLon, lat, lon);
				}
				lastTripLat = lat;
				lastTripLon = lon;
				hasLastTripCoord = true;
			}

			this.lastLocation = loc;
			this.lastLat = lat;
			this.lastLon = lon;
			this.lastAccuracy = acc;
			this.lastSpeedKmh = cleanSpeed;
			if (loc.hasAltitude() && !isTeleportSpike) {
				this.lastAltM = loc.getAltitude();
				if (!hasSmoothGpsAlt) {
					smoothGpsAltM = this.lastAltM;
					hasSmoothGpsAlt = true;
				} else if (acc <= 35f) {
					smoothGpsAltM = smoothGpsAltM * 0.72 + this.lastAltM * 0.28;
				}
				if (hasBarometer && baroHpa > 300.0 && acc <= 35f) {
					double rawBaroAlt = 44330.0 * (1.0 - Math.pow(baroHpa / 1013.25, 0.1903));
					double targetOff = this.lastAltM - rawBaroAlt;
					baroAltOffsetM = hasBaroOffset ? (baroAltOffsetM * 0.90 + targetOff * 0.10) : targetOff;
					hasBaroOffset = true;
					baroLiveAltM = rawBaroAlt + baroAltOffsetM;
				}
				// v3.9.8: GPS + Baro Road-Grade Pitch & Vertical Climb/Descent Rate
				double altNow = (hasBarometer && hasBaroOffset) ? baroLiveAltM : smoothGpsAltM;
				if (!hasGradeRef) {
					gradeRefAltM = altNow;
					gradeRefLat = lat;
					gradeRefLon = lon;
					gradeRefMs = nowMs;
					hasGradeRef = true;
				} else {
					double dDistM = haversineKm(gradeRefLat, gradeRefLon, lat, lon) * 1000.0;
					double dTimeSec = (nowMs - gradeRefMs) / 1000.0;
					if (liveSpeedKmh < 1.5) {
						latestGpsGradeDeg *= 0.65;
						latestGpsClimbMpm *= 0.50;
						if (!hasBarometer) {
							climbRateMpm *= 0.45;
							if (Math.abs(climbRateMpm) < 0.3) climbRateMpm = 0.0;
						}
						gradeRefAltM = altNow; gradeRefLat = lat; gradeRefLon = lon; gradeRefMs = nowMs;
					} else if (dDistM >= 22.0 && dTimeSec >= 1.5 && acc <= 32f) {
						double dAltM = altNow - gradeRefAltM;
						double rawGradeDeg = clamp(Math.toDegrees(Math.atan2(dAltM, dDistM)), -30.0, 30.0);
						double rawGpsClimb = clamp((dAltM / Math.max(0.02, dTimeSec / 60.0)), -60.0, 60.0);
						latestGpsGradeDeg = latestGpsGradeDeg * 0.55 + rawGradeDeg * 0.45;
						latestGpsClimbMpm = latestGpsClimbMpm * 0.55 + rawGpsClimb * 0.45;
						if (gpsFusionEnabled) {
							if (!hasBarometer) {
								// Phone without barometer: GPS smoothly drives Climb/Desc indicator!
								climbRateMpm = climbRateMpm * 0.55 + latestGpsClimbMpm * 0.45;
							} else {
								// Phone with barometer: gently fuse GPS vertical rate to kill baro pressure drift!
								climbRateMpm = climbRateMpm * 0.82 + latestGpsClimbMpm * 0.18;
							}
						}
						gradeRefAltM = altNow; gradeRefLat = lat; gradeRefLon = lon; gradeRefMs = nowMs;
					} else if (dTimeSec > 10.0) {
						gradeRefAltM = altNow; gradeRefLat = lat; gradeRefLon = lon; gradeRefMs = nowMs;
					}
				}
			}

			// v3.9.6: Seamless Speed-Blended Gyro + Cabin-Calibrated Magnetometer + GPS Course Compass EKF
			if (loc.hasBearing() && !isTeleportSpike && acc <= 40f && (liveSpeedKmh >= 5.0 || isSeed)) {
				double gpsBrg = wrap360(loc.getBearing());
				this.lastHeading = gpsBrg;
				if (hasHwCompassVal && liveSpeedKmh >= 12.0 && Math.abs(yawRateRadSec) < 0.18) {
					double obsOff = wrap180(gpsBrg - hwCompassDeg);
					if (!hasMagCabinOffset) {
						magCabinOffsetDeg = obsOff;
						hasMagCabinOffset = true;
					} else {
						double dOff = wrap180(obsOff - magCabinOffsetDeg);
						magCabinOffsetDeg = wrap180(magCabinOffsetDeg + dOff * 0.08);
					}
				}
				if (!hasFusedHeading || isSeed) {
					fusedHeadingDeg = gpsBrg;
					hasFusedHeading = true;
				} else {
					double kGps = clamp((liveSpeedKmh - 4.0) / 22.0, 0.05, 1.0) * (hasHwGyro ? 0.28 : 0.65);
					double err = wrap180(gpsBrg - fusedHeadingDeg);
					fusedHeadingDeg = wrap360(fusedHeadingDeg + err * kGps);
				}
				this.liveHeading = fusedHeadingDeg;
				this.headingSrcCode = 0;
			} else if (hasFusedHeading) {
				this.liveHeading = fusedHeadingDeg;
				this.headingSrcCode = hasHwCompassVal ? 1 : 0;
			} else if (hasHwCompassVal) {
				this.liveHeading = wrap360(hwCompassDeg + (hasMagCabinOffset ? magCabinOffsetDeg : 0.0));
				this.headingSrcCode = 1;
			} else {
				this.liveHeading = this.lastHeading;
				this.headingSrcCode = 0;
			}
			this.gpsLive = true;
			this.fastPushDirty = true;
		}

		if (!isSeed && locationUpdatesActive && (liveSpeedKmh >= 3.0 || !"idle".equals(tripState))) {
			if (currentWatchdogMs > 1000L) {
				currentWatchdogMs = 1000L;
				sensorHandler.removeCallbacks(dwellWatchdog);
				sensorHandler.postDelayed(dwellWatchdog, 1000L);
			}
			updateAdaptiveLocationRateInternal();
		}
		maybeReverseGeocode(loc);
		notifyListenerIfVisible();
		pushCarWidgetTelemetryIfActive(false);
		if (cockpitVisible) {
			synchronized (lock) {
				fastPushDirty = false;
				lastFastPushMs = System.currentTimeMillis();
				lastPushedSpeed = liveSpeedKmh;
				lastPushedHeading = liveHeading;
				lastPushedPitch = curPitchDeg;
				lastPushedRoll = curRollDeg;
				lastPushedLonG = curLonG;
				lastPushedLatG = curLatG;
			}
			pushFastSensorFrameIfVisible();
		}
	}

	private void pushPreTripSampleLocked(double lat, double lon, double spd, String place, long tsMs) {
		preTripRing.addLast(new FixSample(lat, lon, spd, place, tsMs));
		long cutoff = tsMs - RING_WINDOW_MS;
		while (preTripRing.size() > MAX_RING_SAMPLES || (preTripRing.size() > 2 && preTripRing.peekFirst().tsMs < cutoff)) {
			preTripRing.removeFirst();
		}
	}

	private void enterArmingFromRingLocked(double curLat, double curLon, double dKmRaw, double dtSec, boolean validStep, String curPlace) {
		tripState = "arming";
		armPoints.clear();
		if (preTripRing.isEmpty()) {
			armStartLat = hasStationaryCoord ? lastStationaryLat : curLat;
			armStartLon = hasStationaryCoord ? lastStationaryLon : curLon;
			armStartPlace = !lastStationaryPlace.isEmpty() ? lastStationaryPlace : curPlace;
			hasArmStart = true;
			armKm = validStep ? dKmRaw : 0.0;
			armSec = Math.max(1.0, dtSec);
			armLowSpeedSec = 0.0;
			armPoints.add(new double[]{armStartLat, armStartLon});
			if (haversineKm(armStartLat, armStartLon, curLat, curLon) >= 0.02) {
				armPoints.add(new double[]{curLat, curLon});
			}
			return;
		}

		List<FixSample> list = new ArrayList<>(preTripRing);
		int anchorIdx = 0;
		for (int i = list.size() - 1; i >= 0; i--) {
			if (list.get(i).speedKmh < 2.5) {
				anchorIdx = i;
				break;
			}
		}
		FixSample anchor = list.get(anchorIdx);
		armStartLat = anchor.lat;
		armStartLon = anchor.lon;
		armStartPlace = !anchor.place.isEmpty() ? anchor.place : (!lastStationaryPlace.isEmpty() ? lastStationaryPlace : curPlace);
		hasArmStart = true;
		armPoints.add(new double[]{anchor.lat, anchor.lon});

		double dist = 0.0;
		for (int i = anchorIdx + 1; i < list.size(); i++) {
			FixSample a = list.get(i - 1);
			FixSample b = list.get(i);
			double d = haversineKm(a.lat, a.lon, b.lat, b.lon);
			if (d >= 0.002 && d <= 0.8) {
				dist += d;
				double[] lp = armPoints.get(armPoints.size() - 1);
				if (haversineKm(lp[0], lp[1], b.lat, b.lon) >= 0.025) {
					armPoints.add(new double[]{b.lat, b.lon});
				}
			}
		}
		long spanSec = Math.max(1L, (list.get(list.size() - 1).tsMs - anchor.tsMs) / 1000L);
		armKm = Math.max(dist, validStep ? dKmRaw : 0.0);
		armSec = Math.max(dtSec, Math.min(25.0, (double) spanSec));
		armLowSpeedSec = 0.0;
		if (haversineKm(armPoints.get(armPoints.size() - 1)[0], armPoints.get(armPoints.size() - 1)[1], curLat, curLon) >= 0.02) {
			armPoints.add(new double[]{curLat, curLon});
		}
	}

	private void resetTripLocked(double lat, double lon, @Nullable String place) {
		tripState = "idle";
		activeTripId = "";
		tripKm = 0.0;
		maxKmh = 0.0;
		tripSec = 0.0;
		tripIdleSec = 0.0;
		tripJamDwell = false;
		tripJamCount = 0;
		tripParkedFlushed = false;
		lastCheckpointMs = 0L;
		lastCheckpointKm = 0.0;
		hasArmStart = false;
		armKm = 0.0;
		armSec = 0.0;
		armLowSpeedSec = 0.0;
		armPoints.clear();
		hasDwellAnchor = false;
		dwellStartMs = 0L;
		tripStartLat = lat;
		tripStartLon = lon;
		tripStartPlace = (place != null) ? place : "";
		hasTripStart = true;
		tripPoints.clear();
		tripPoints.add(new double[]{lat, lon});
		prefs.edit().remove(KEY_NATIVE_ACTIVE_TRIP).apply();
	}

	// =========================================================================
	// Write-Ahead Persistence, Boot Recovery & Manual Save / Reset
	// =========================================================================

	public void flushActiveTripNow() {
		synchronized (lock) {
			if ("driving".equals(tripState)) {
				checkpointActiveTripLocked(true);
			} else if ("arming".equals(tripState)) {
				double disp = hasArmStart ? haversineKm(armStartLat, armStartLon, lastLat, lastLon) : 0.0;
				if (Math.max(armKm, disp) >= 0.15) {
					tripState = "driving";
					activeTripId = "tr_" + System.currentTimeMillis();
					tripStartLat = hasArmStart ? armStartLat : lastLat;
					tripStartLon = hasArmStart ? armStartLon : lastLon;
					tripStartPlace = !armStartPlace.isEmpty() ? armStartPlace : (cachedPlaceName != null ? cachedPlaceName : "");
					hasTripStart = true;
					tripKm = Math.max(armKm, disp);
					tripSec = Math.max(15.0, armSec);
					tripPoints.clear();
					if (armPoints.size() >= 2) tripPoints.addAll(armPoints);
					else {
						tripPoints.add(new double[]{tripStartLat, tripStartLon});
						tripPoints.add(new double[]{lastLat, lastLon});
					}
					checkpointActiveTripLocked(true);
				}
			}
		}
	}

	private void checkpointActiveTripLocked(boolean force) {
		if (!"driving".equals(tripState)) return;
		double straight = hasTripStart ? haversineKm(tripStartLat, tripStartLon, lastLat, lastLon) : 0.0;
		double distNow = Math.max(tripKm, straight);
		if (!force && distNow < 0.08 && tripSec < 8.0) return;
		long nowMs = System.currentTimeMillis();
		if (!force && (nowMs - lastCheckpointMs) < 5000L && Math.abs(distNow - lastCheckpointKm) < 0.10) return;

		JSONObject rec = buildTripRecordLocked(true, true);
		if (rec != null) {
			prefs.edit().putString(KEY_NATIVE_ACTIVE_TRIP, rec.toString()).apply();
			lastCheckpointMs = nowMs;
			lastCheckpointKm = distNow;
		}
	}

	private void recoverPersistedTripOnStart(boolean resumingInCarMode) {
		synchronized (lock) {
			if (bootRecovered) return;
			bootRecovered = true;

			// Car mode: stitch active trips across Wireless AA / Headunit Revived reconnects up to
			// configured tripDwellMin (120s..300s while driving, 90s when stopped at a traffic light).
			// Phone mode: stay strict (45s / 10s) so opening Phone UI after parking finalizes promptly.
			long maxGapCutoffMs = resumingInCarMode
					? Math.max(TRIP_RESUME_CAR_MIN_GAP_MS, Math.min(TRIP_RESUME_CAR_MAX_GAP_MS, Math.round(cfgTripDwellSec * 1000.0)))
					: TRIP_RESUME_PHONE_MAX_GAP_MS;
			long lowSpeedCutoffMs = resumingInCarMode
					? TRIP_RESUME_LOW_SPEED_CAR_GAP_MS
					: TRIP_RESUME_LOW_SPEED_PHONE_GAP_MS;

			if ("driving".equals(tripState)) {
				long inRamAgeMs = (lastFixWallMs > 0L) ? (System.currentTimeMillis() - lastFixWallMs) : 0L;
				boolean inRamStale = inRamAgeMs >= maxGapCutoffMs
						|| (lastSpeedKmh < 5.0 && inRamAgeMs >= lowSpeedCutoffMs);
				if (inRamStale) {
					if (tripKm >= 0.15 && tripSec >= 15.0) {
						Log.i("CockpitTelemetryEngine: [TRIP] warm-resume auto-finalizing stale in-RAM trip "
								+ activeTripId + " (age=" + (inRamAgeMs / 1000L) + "s, carMode=" + resumingInCarMode + ")");
						finalizeActiveTripLocked(true);
					} else {
						resetTripLocked(lastLat, lastLon, cachedPlaceName);
					}
					return;
				}
				if (inRamAgeMs >= 5_000L) {
					Log.i("CockpitTelemetryEngine: [TRIP] stitched active in-RAM trip " + activeTripId
							+ " across " + (inRamAgeMs / 1000L) + "s reconnect (carMode=" + resumingInCarMode + ")");
				}
				return; // Recent active trip still valid in RAM
			}

			String raw = prefs.getString(KEY_NATIVE_ACTIVE_TRIP, "");
			if (raw == null || raw.isEmpty()) return;
			try {
				JSONObject rec = new JSONObject(raw);
				String id = rec.optString("id", "");
				if (id.isEmpty()) {
					prefs.edit().remove(KEY_NATIVE_ACTIVE_TRIP).apply();
					return;
				}
				long lastUpd = rec.optLong("lastUpdateMs", 0L);
				double lastSpd = rec.optDouble("lastSpeedKmh", 0.0);
				long ageMs = System.currentTimeMillis() - lastUpd;
				boolean shouldFinalize = ageMs >= maxGapCutoffMs
						|| (lastSpd < 5.0 && ageMs >= lowSpeedCutoffMs);

				if (shouldFinalize) {
					rec.put("inProgress", false);
					rec.put("autoSaved", true);
					enqueueCompletedTripLocked(rec);
					prefs.edit().remove(KEY_NATIVE_ACTIVE_TRIP).apply();
					Log.i("CockpitTelemetryEngine: recovered & finalized pre-saved trip " + id
							+ " (age=" + (ageMs / 1000L) + "s, carMode=" + resumingInCarMode + ")");
				} else {
					tripState = "driving";
					activeTripId = id;
					tripKm = rec.optDouble("distKm", 0.0);
					tripSec = rec.optDouble("durationSec", rec.optInt("durationMin", 1) * 60.0);
					maxKmh = rec.optDouble("maxKmh", 0.0);
					tripStartLat = rec.optDouble("startLat", lastLat);
					tripStartLon = rec.optDouble("startLon", lastLon);
					tripStartPlace = rec.optString("origin", "");
					hasTripStart = true;
					tripPoints.clear();
					JSONArray pts = rec.optJSONArray("points");
					if (pts != null) {
						for (int i = 0; i < pts.length(); i++) {
							JSONArray p = pts.optJSONArray(i);
							if (p != null && p.length() >= 2) {
								tripPoints.add(new double[]{p.optDouble(0), p.optDouble(1)});
							}
						}
					}
					lastCheckpointMs = lastUpd;
					lastCheckpointKm = tripKm;
					Log.i("CockpitTelemetryEngine: seamlessly resumed active trip " + id
							+ " (age=" + (ageMs / 1000L) + "s, carMode=" + resumingInCarMode + ")");
				}
			} catch (Exception ex) {
				Log.w(ex, "CockpitTelemetryEngine: failed recovering persisted trip");
				prefs.edit().remove(KEY_NATIVE_ACTIVE_TRIP).apply();
			}
		}
	}

	@Nullable
	private JSONObject finalizeActiveTripLocked(boolean isAutoSave) {
		JSONObject rec = buildTripRecordLocked(isAutoSave, false);
		if (rec != null) {
			enqueueCompletedTripLocked(rec);
			Log.i("CockpitTelemetryEngine: [TRIP] finalized " + rec.optString("id") + " (" + rec.optDouble("distKm") + " km, " + rec.optInt("durationMin") + "m, auto=" + isAutoSave + ")");
		}
		resetTripLocked(lastLat, lastLon, cachedPlaceName);
		return rec;
	}

	@NonNull
	public String saveTripManuallyNow() {
		JSONObject rec;
		synchronized (lock) {
			rec = finalizeActiveTripLocked(false);
		}
		notifyListenerIfVisible();
		return (rec != null) ? rec.toString() : "";
	}

	private void finalizeActiveTripOnCarDisconnectInternal() {
		JSONObject rec = null;
		synchronized (lock) {
			if ("arming".equals(tripState)) {
				double disp = hasArmStart ? haversineKm(armStartLat, armStartLon, lastLat, lastLon) : 0.0;
				if (Math.max(armKm, disp) >= 0.15) {
					tripState = "driving";
					activeTripId = "tr_" + System.currentTimeMillis();
					tripStartLat = hasArmStart ? armStartLat : lastLat;
					tripStartLon = hasArmStart ? armStartLon : lastLon;
					tripStartPlace = !armStartPlace.isEmpty() ? armStartPlace : (cachedPlaceName != null ? cachedPlaceName : "");
					hasTripStart = true;
					tripKm = Math.max(armKm, disp);
					tripSec = Math.max(15.0, armSec);
					tripPoints.clear();
					if (armPoints.size() >= 2) tripPoints.addAll(armPoints);
					else {
						tripPoints.add(new double[]{tripStartLat, tripStartLon});
						tripPoints.add(new double[]{lastLat, lastLon});
					}
				}
			}
			if ("driving".equals(tripState)) {
				rec = finalizeActiveTripLocked(true);
			}
		}
		if (rec != null) {
			Log.i("[" + MODULE_VER + "] CockpitTelemetryEngine: [TRIP] finalized immediately on car disconnect -> "
					+ rec.optString("id"));
			notifyListenerIfVisible();
			pushCarWidgetTelemetryIfActive(true);
		}
	}

	public void resetActiveTripNow() {
		synchronized (lock) {
			resetTripLocked(lastLat, lastLon, cachedPlaceName);
		}
		notifyListenerIfVisible();
	}

	private void enqueueCompletedTripLocked(@NonNull JSONObject rec) {
		try {
			String raw = prefs.getString(KEY_NATIVE_COMPLETED_TRIPS, "[]");
			JSONArray arr = (raw != null && !raw.isEmpty()) ? new JSONArray(raw) : new JSONArray();
			String newId = rec.optString("id", "");
			JSONArray out = new JSONArray();
			out.put(rec);
			for (int i = 0; i < arr.length() && out.length() < MAX_COMPLETED_QUEUE; i++) {
				JSONObject existing = arr.optJSONObject(i);
				if (existing != null && !newId.equals(existing.optString("id", ""))) {
					out.put(existing);
				}
			}
			prefs.edit().putString(KEY_NATIVE_COMPLETED_TRIPS, out.toString()).apply();
			cachedHasCompletedTrips = true;
		} catch (Exception ex) {
			Log.w(ex, "CockpitTelemetryEngine: failed enqueueing completed trip");
		}
	}

	@NonNull
	public String consumeCompletedTripsJson() {
		synchronized (lock) {
			cachedHasCompletedTrips = false;
			String raw = prefs.getString(KEY_NATIVE_COMPLETED_TRIPS, "[]");
			if (raw == null || raw.isEmpty() || "[]".equals(raw)) return "[]";
			prefs.edit().remove(KEY_NATIVE_COMPLETED_TRIPS).apply();
			return raw;
		}
	}

	private boolean hasCompletedTripsLocked() {
		return cachedHasCompletedTrips;
	}

	@Nullable
	private JSONObject buildTripRecordLocked(boolean isAutoSave, boolean isInProgress) {
		try {
			double sLat = round6(hasTripStart ? tripStartLat : (tripPoints.isEmpty() ? lastLat : tripPoints.get(0)[0]));
			double sLon = round6(hasTripStart ? tripStartLon : (tripPoints.isEmpty() ? lastLon : tripPoints.get(0)[1]));
			double eLat = round6(lastLat);
			double eLon = round6(lastLon);

			double straightKm = haversineKm(sLat, sLon, eLat, eLon);
			double dist = Math.max(0.1, Math.max(tripKm, straightKm));
			int durSec = Math.max(10, (int) Math.round(tripSec > 0 ? tripSec : 60.0));
			int durMin = Math.max(1, (int) Math.round(durSec / 60.0));
			int avgKmh = Math.max(1, (int) Math.round(dist / Math.max(0.016, durSec / 3600.0)));
			int maxVal = Math.max(avgKmh, (int) Math.round(maxKmh));

			if (activeTripId == null || activeTripId.isEmpty()) {
				activeTripId = "tr_" + System.currentTimeMillis();
			}

			Date now = new Date();
			SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
			SimpleDateFormat tf = new SimpleDateFormat("HH:mm", Locale.US);

			String origin = (tripStartPlace != null && !tripStartPlace.isEmpty())
					? tripStartPlace
					: String.format(Locale.US, "Start (%.4f, %.4f)", sLat, sLon);
			String dest = (cachedPlaceName != null && !cachedPlaceName.isEmpty())
					? cachedPlaceName
					: String.format(Locale.US, "End (%.4f, %.4f)", eLat, eLon);

			List<double[]> rawPts = new ArrayList<>();
			if (tripPoints.size() >= 2) {
				rawPts.addAll(tripPoints);
			} else {
				rawPts.add(new double[]{sLat, sLon});
				rawPts.add(new double[]{eLat, eLon});
			}
			List<double[]> pts = sanitizeAndSimplifyPolyline(rawPts, MAX_STORED_POINTS);
			if (pts.size() >= 2) {
				sLat = round6(pts.get(0)[0]);
				sLon = round6(pts.get(0)[1]);
				eLat = round6(pts.get(pts.size() - 1)[0]);
				eLon = round6(pts.get(pts.size() - 1)[1]);
			}
			double polyDistKm = computePolylineDistKm(pts);
			if (polyDistKm > 0.05) {
				dist = Math.max(0.1, Math.min(Math.max(dist, polyDistKm * 0.92), polyDistKm * 1.25));
				avgKmh = Math.max(1, (int) Math.round(dist / Math.max(0.016, durSec / 3600.0)));
				maxVal = Math.max(avgKmh, (int) Math.round(maxKmh));
			}

			JSONArray ptsArr = new JSONArray();
			for (double[] p : pts) {
				JSONArray pair = new JSONArray();
				pair.put(round5(p[0]));
				pair.put(round5(p[1]));
				ptsArr.put(pair);
			}

			JSONObject o = new JSONObject();
			o.put("id", activeTripId);
			o.put("dateStr", df.format(now));
			o.put("timeStr", tf.format(now));
			o.put("origin", origin);
			o.put("destination", dest);
			o.put("startLat", sLat);
			o.put("startLon", sLon);
			o.put("endLat", eLat);
			o.put("endLon", eLon);
			o.put("distKm", Math.round(dist * 10.0) / 10.0);
			o.put("durationMin", durMin);
			o.put("durationSec", durSec);
			o.put("avgKmh", avgKmh);
			o.put("maxKmh", maxVal);
			o.put("elevGainM", Math.max(0, (int) Math.round(lastAltM)));
			o.put("autoSaved", isAutoSave);
			o.put("inProgress", isInProgress);
			o.put("lastUpdateMs", System.currentTimeMillis());
			o.put("lastSpeedKmh", Math.round(lastSpeedKmh * 10.0) / 10.0);
			o.put("points", ptsArr);
			return o;
		} catch (Exception ex) {
			Log.w(ex, "CockpitTelemetryEngine: buildTripRecord failed");
			return null;
		}
	}

	// =========================================================================
	// Full Snapshot JSON for Cockpit JS Sync (1 Hz when visible, instant on resume)
	// =========================================================================

	@NonNull
	public String buildTelemetrySnapshotJson() {
		synchronized (lock) {
			try {
				JSONObject o = new JSONObject();
				o.put("nativeEngine", true);
				o.put("lat", lastLat);
				o.put("lon", lastLon);
				o.put("speedKmh", liveSpeedKmh);
				o.put("tripSpeedKmh", lastSpeedKmh);
				o.put("smoothSpeedKmh", smoothSpeedKmh);
				o.put("heading", liveHeading);
				o.put("headingSrc", headingSrcCode);
				o.put("alt", (hasBarometer && hasBaroOffset) ? baroLiveAltM : lastAltM);
				o.put("imuEnabled", imuEnabled);
				o.put("imuMode", imuModeCode);
				o.put("hasBaro", hasBarometer);
				o.put("gpsFusionEnabled", gpsFusionEnabled);
				o.put("gpsGradeDeg", Math.round(latestGpsGradeDeg * 10.0) / 10.0);
				o.put("gpsLonG", Math.round(latestGpsLonG * 100.0) / 100.0);
				o.put("gpsLatG", Math.round(latestGpsLatG * 100.0) / 100.0);
				o.put("accuracy", lastAccuracy);
				o.put("gpsLive", gpsLive);
				o.put("timeMs", lastFixWallMs > 0L ? lastFixWallMs : System.currentTimeMillis());
				o.put("deviceTz", TimeZone.getDefault().getID());
				if (cachedPlaceName != null && !cachedPlaceName.isEmpty()) o.put("placeName", cachedPlaceName);
				if (cachedCountryCode != null && !cachedCountryCode.isEmpty()) o.put("countryCode", cachedCountryCode);

				JSONObject trip = new JSONObject();
				trip.put("state", tripState);
				trip.put("id", activeTripId);
				trip.put("distKm", Math.round(tripKm * 1000.0) / 1000.0);
				trip.put("maxKmh", Math.round(maxKmh * 10.0) / 10.0);
				trip.put("durSec", Math.round(tripSec));
				trip.put("idleSec", Math.round(tripIdleSec));
				trip.put("jamDwell", tripJamDwell);
				trip.put("jamCount", tripJamCount);
				trip.put("armSec", Math.round(armSec));
				trip.put("armKm", Math.round(armKm * 1000.0) / 1000.0);
				trip.put("startLat", hasTripStart ? tripStartLat : lastLat);
				trip.put("startLon", hasTripStart ? tripStartLon : lastLon);
				trip.put("startPlace", tripStartPlace != null ? tripStartPlace : "");
				trip.put("peakG", peakG);
				trip.put("ecoScore", Math.round(ecoScore));

				JSONArray pts = new JSONArray();
				int step = Math.max(1, tripPoints.size() / MAX_STORED_POINTS);
				for (int i = 0; i < tripPoints.size(); i += step) {
					double[] p = tripPoints.get(i);
					JSONArray pair = new JSONArray();
					pair.put(round5(p[0]));
					pair.put(round5(p[1]));
					pts.put(pair);
				}
				if (!tripPoints.isEmpty()) {
					double[] lastP = tripPoints.get(tripPoints.size() - 1);
					JSONArray pair = new JSONArray();
					pair.put(round5(lastP[0]));
					pair.put(round5(lastP[1]));
					pts.put(pair);
				}
				trip.put("points", pts);
				o.put("trip", trip);
				o.put("hasCompletedTrips", hasCompletedTripsLocked());
				return o.toString();
			} catch (Exception ex) {
				Log.w(ex, "CockpitTelemetryEngine: snapshot JSON failed");
				return "{}";
			}
		}
	}

	private static void appendFixed(@NonNull StringBuilder sb, double val, int decimals) {
		if (Double.isNaN(val) || Double.isInfinite(val)) val = 0.0;
		if (decimals <= 0) {
			sb.append(Math.round(val));
			return;
		}
		long scale = (decimals == 1) ? 10L : (decimals == 2 ? 100L : 1000L);
		long scaled = Math.round(val * scale);
		if (scaled < 0L) {
			sb.append('-');
			scaled = -scaled;
		}
		long whole = scaled / scale;
		long frac = scaled % scale;
		sb.append(whole).append('.');
		if (decimals == 2 && frac < 10L) sb.append('0');
		else if (decimals == 3) {
			if (frac < 10L) sb.append("00");
			else if (frac < 100L) sb.append('0');
		}
		sb.append(frac);
	}

	@NonNull
	public String buildFastSensorArgs() {
		synchronized (lock) {
			double altOut = (hasBarometer && hasBaroOffset) ? baroLiveAltM : lastAltM;
			double elNow = (perfStateCode == 2 && perfStartMs > 0L)
					? Math.max(0.0, (System.currentTimeMillis() - perfStartMs) / 1000.0)
					: perfElapsedSec;
			StringBuilder sb = fastArgsSb;
			sb.setLength(0);
			appendFixed(sb, liveSpeedKmh, 2); sb.append(',');
			appendFixed(sb, liveHeading, 1); sb.append(',');
			appendFixed(sb, curLatG, 3); sb.append(',');
			appendFixed(sb, curLonG, 3); sb.append(',');
			appendFixed(sb, curTotalG, 3); sb.append(',');
			appendFixed(sb, peakG, 2); sb.append(',');
			sb.append(Math.round(ecoScore)).append(',');
			appendFixed(sb, curPitchDeg, 1); sb.append(',');
			appendFixed(sb, curRollDeg, 1); sb.append(',');
			appendFixed(sb, curRoughness, 0); sb.append(',');
			appendFixed(sb, baroHpa, 1); sb.append(',');
			appendFixed(sb, altOut, 1); sb.append(',');
			appendFixed(sb, climbRateMpm, 1); sb.append(',');
			sb.append(harshBrakeCount).append(',');
			sb.append(hardAccelCount).append(',');
			sb.append(perfStateCode).append(',');
			appendFixed(sb, perf060Sec, 1); sb.append(',');
			appendFixed(sb, perf0100Sec, 1); sb.append(',');
			appendFixed(sb, perfBest0100Sec, 1); sb.append(',');
			appendFixed(sb, elNow, 1); sb.append(',');
			sb.append(imuModeCode).append(',');
			sb.append(hasBarometer ? 1 : 0).append(',');
			sb.append(headingSrcCode);
			return sb.toString();
		}
	}

	private void pushFastSensorFrameIfVisible() {
		if (!cockpitVisible) return;
		List<TelemetryListener> targets;
		String args;
		synchronized (lock) {
			targets = null;
			for (int i = listenerEntries.size() - 1; i >= 0; i--) {
				ListenerEntry e = listenerEntries.get(i);
				TelemetryListener l = e.ref.get();
				if (l == null) {
					listenerEntries.remove(i);
				} else if (e.visible) {
					if (targets == null) targets = new ArrayList<>(2);
					targets.add(l);
				}
			}
			if (targets == null || targets.isEmpty()) return;
			args = buildFastSensorArgs();
		}
		for (int i = 0; i < targets.size(); i++) {
			targets.get(i).onFastSensorFrame(args);
		}
	}

	private void notifyListenerIfVisible() {
		if (!cockpitVisible) return;
		List<TelemetryListener> targets;
		String json;
		boolean hasCompleted;
		synchronized (lock) {
			targets = null;
			for (int i = listenerEntries.size() - 1; i >= 0; i--) {
				ListenerEntry e = listenerEntries.get(i);
				TelemetryListener l = e.ref.get();
				if (l == null) {
					listenerEntries.remove(i);
				} else if (e.visible) {
					if (targets == null) targets = new ArrayList<>(2);
					targets.add(l);
				}
			}
			if (targets == null || targets.isEmpty()) return;
			json = buildTelemetrySnapshotJson();
			hasCompleted = hasCompletedTripsLocked();
		}
		for (int i = 0; i < targets.size(); i++) {
			targets.get(i).onTelemetryUpdated(json, hasCompleted);
		}
	}

	// =========================================================================
	// Background Reverse Geocoding (Works even while Cockpit WebView is hidden)
	// =========================================================================

	private void maybeReverseGeocode(@NonNull Location loc) {
		if (!Geocoder.isPresent()) return;
		long now = System.currentTimeMillis();
		boolean movedEnough = (lastGeocodedLocation == null)
				|| (loc.distanceTo(lastGeocodedLocation) >= GEOCODE_MIN_DISTANCE_M);
		if (!movedEnough) return;
		if ((now - lastGeocodeAttemptMs) < GEOCODE_MIN_INTERVAL_MS) return;

		lastGeocodeAttemptMs = now;
		final Location target = new Location(loc);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			Api33GeocoderHelper.reverseGeocode(appCtx, target.getLatitude(), target.getLongitude(),
					address -> applyGeocodedAddress(target, address));
		} else {
			GEOCODE_EXECUTOR.execute(() -> {
				try {
					Geocoder gc = new Geocoder(appCtx, Locale.getDefault());
					@SuppressWarnings("deprecation")
					List<Address> list = gc.getFromLocation(target.getLatitude(), target.getLongitude(), 1);
					Address addr = (list != null && !list.isEmpty()) ? list.get(0) : null;
					applyGeocodedAddress(target, addr);
				} catch (Exception ignored) {
				}
			});
		}
	}

	private void applyGeocodedAddress(@NonNull Location target, @Nullable Address address) {
		if (address == null) return;
		String place = formatPlaceName(address);
		String country = address.getCountryCode();
		boolean changed = false;
		synchronized (lock) {
			lastGeocodedLocation = target;
			if (place != null && !place.isEmpty() && !place.equals(cachedPlaceName)) {
				cachedPlaceName = place;
				if ("idle".equals(tripState) && (tripStartPlace == null || tripStartPlace.isEmpty())) {
					tripStartPlace = place;
					lastStationaryPlace = place;
				}
				changed = true;
			}
			if (country != null && !country.isEmpty() && !country.equals(cachedCountryCode)) {
				cachedCountryCode = country.toUpperCase(Locale.US);
				changed = true;
			}
		}
		if (changed) {
			notifyListenerIfVisible();
		}
	}

	@Nullable
	private static String formatPlaceName(@NonNull Address a) {
		String primary = firstNonEmpty(a.getLocality(), a.getSubLocality(), a.getSubAdminArea());
		String secondary = firstNonEmpty(a.getAdminArea(), a.getCountryName());
		if (primary != null && secondary != null && !primary.equalsIgnoreCase(secondary)) {
			return primary + ", " + secondary;
		}
		return firstNonEmpty(primary, secondary, a.getFeatureName());
	}

	@Nullable
	private static String firstNonEmpty(@Nullable String... vals) {
		for (String v : vals) {
			if (v != null) {
				String t = v.trim();
				if (!t.isEmpty()) return t;
			}
		}
		return null;
	}

	private interface GeocodeCallback {
		void onAddress(@Nullable Address address);
	}

	@RequiresApi(Build.VERSION_CODES.TIRAMISU)
	private static final class Api33GeocoderHelper {
		static void reverseGeocode(@NonNull Context ctx, double lat, double lon,
								   @NonNull GeocodeCallback cb) {
			try {
				Geocoder gc = new Geocoder(ctx, Locale.getDefault());
				gc.getFromLocation(lat, lon, 1, new Geocoder.GeocodeListener() {
					@Override
					public void onGeocode(@NonNull List<Address> addresses) {
						cb.onAddress(addresses.isEmpty() ? null : addresses.get(0));
					}

					@Override
					public void onError(@Nullable String errorMessage) {
					}
				});
			} catch (Exception ignored) {
			}
		}
	}

	// =========================================================================
	// Math Utilities
	// =========================================================================

	private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
		double r = 6371.0;
		double dLat = Math.toRadians(lat2 - lat1);
		double dLon = Math.toRadians(lon2 - lon1);
		double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
				+ Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
				* Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
		return r * 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
	}

	private static double computePolylineDistKm(@NonNull List<double[]> pts) {
		double sum = 0.0;
		for (int i = 1; i < pts.size(); i++) {
			sum += haversineKm(pts.get(i - 1)[0], pts.get(i - 1)[1], pts.get(i)[0], pts.get(i)[1]);
		}
		return sum;
	}

	private static double perpDistKm(double[] p, double[] a, double[] b) {
		double latScale = 111.32;
		double lonScale = 111.32 * Math.cos(Math.toRadians((a[0] + b[0]) * 0.5));
		double ax = a[1] * lonScale, ay = a[0] * latScale;
		double bx = b[1] * lonScale, by = b[0] * latScale;
		double px = p[1] * lonScale, py = p[0] * latScale;
		double dx = bx - ax, dy = by - ay;
		double lenSq = dx * dx + dy * dy;
		if (lenSq < 1e-10) return Math.hypot(px - ax, py - ay);
		double t = clamp(((px - ax) * dx + (py - ay) * dy) / lenSq, 0.0, 1.0);
		return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
	}

	private static void dpRecurse(@NonNull List<double[]> pts, int s, int e, double epsKm, @NonNull boolean[] keep) {
		if (e <= s + 1) return;
		double maxD = -1.0;
		int idx = -1;
		for (int i = s + 1; i < e; i++) {
			double d = perpDistKm(pts.get(i), pts.get(s), pts.get(e));
			if (d > maxD) {
				maxD = d;
				idx = i;
			}
		}
		if (maxD > epsKm && idx > s && idx < e) {
			keep[idx] = true;
			dpRecurse(pts, s, idx, epsKm, keep);
			dpRecurse(pts, idx, e, epsKm, keep);
		}
	}

	@NonNull
	private static List<double[]> sanitizeAndSimplifyPolyline(@NonNull List<double[]> input, int maxPts) {
		List<double[]> pts = new ArrayList<>();
		for (double[] p : input) {
			if (p != null && p.length >= 2 && !Double.isNaN(p[0]) && !Double.isNaN(p[1])) {
				pts.add(new double[]{round6(p[0]), round6(p[1])});
			}
		}
		if (pts.size() <= 2) return pts;

		for (int pass = 0; pass < 3 && pts.size() > 3; pass++) {
			boolean removed = false;
			List<double[]> next = new ArrayList<>(pts.size());
			next.add(pts.get(0));
			for (int i = 1; i < pts.size() - 1; i++) {
				double[] a = next.get(next.size() - 1);
				double[] b = pts.get(i);
				double[] c = pts.get(i + 1);
				double dAB = haversineKm(a[0], a[1], b[0], b[1]);
				double dBC = haversineKm(b[0], b[1], c[0], c[1]);
				double dAC = haversineKm(a[0], a[1], c[0], c[1]);
				boolean isGlitch = (dAB + dBC > Math.max(0.04, dAC * 2.55) && dAC < 0.30)
						|| (dAB > 0.80 && dBC > 0.80 && dAC < 0.45);
				if (isGlitch) {
					removed = true;
				} else {
					next.add(b);
				}
			}
			next.add(pts.get(pts.size() - 1));
			pts = next;
			if (!removed) break;
		}

		while (pts.size() > 2 && haversineKm(pts.get(0)[0], pts.get(0)[1], pts.get(1)[0], pts.get(1)[1]) < 0.015) {
			pts.remove(1);
		}
		while (pts.size() > 2 && haversineKm(pts.get(pts.size() - 2)[0], pts.get(pts.size() - 2)[1], pts.get(pts.size() - 1)[0], pts.get(pts.size() - 1)[1]) < 0.015) {
			pts.remove(pts.size() - 2);
		}

		if (pts.size() <= maxPts) return pts;

		double eps = 0.012;
		List<double[]> out = pts;
		for (int iter = 0; iter < 8 && out.size() > maxPts; iter++) {
			boolean[] keep = new boolean[pts.size()];
			keep[0] = true;
			keep[pts.size() - 1] = true;
			dpRecurse(pts, 0, pts.size() - 1, eps, keep);
			List<double[]> cand = new ArrayList<>();
			for (int i = 0; i < pts.size(); i++) {
				if (keep[i]) cand.add(pts.get(i));
			}
			out = cand;
			eps *= 1.65;
		}
		if (out.size() > maxPts) {
			List<double[]> copy = new ArrayList<>(out);
			decimateInPlace(copy, maxPts);
			return copy;
		}
		return out;
	}

	private static void decimateInPlace(@NonNull List<double[]> pts, int maxPts) {
		if (pts.size() <= maxPts) return;
		List<double[]> out = new ArrayList<>(maxPts);
		double step = (double) (pts.size() - 1) / (double) (maxPts - 1);
		for (int i = 0; i < maxPts; i++) {
			int idx = Math.min(pts.size() - 1, (int) Math.round(i * step));
			out.add(pts.get(idx));
		}
		pts.clear();
		pts.addAll(out);
	}

	private static double round6(double v) {
		return Math.round(v * 1_000_000.0) / 1_000_000.0;
	}

	private static double round5(double v) {
		return Math.round(v * 100_000.0) / 100_000.0;
	}
}
