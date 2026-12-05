package my.app.permata.addon.web;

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
import android.os.Looper;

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
	private static final String PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_NATIVE_ACTIVE_TRIP = "native_active_trip_json";
	private static final String KEY_NATIVE_COMPLETED_TRIPS = "native_completed_trips_json";
	private static final String KEY_IMU_ENABLED = "imu_fusion_enabled";
	private static final String KEY_IMU_YAW_RAD = "imu_mount_yaw_rad";
	private static final String KEY_IMU_YAW_LOCKED = "imu_mount_yaw_locked";

	private static final long GPS_UPDATE_INTERVAL_MS = 500L;
	private static final long FAST_PUSH_INTERVAL_MS = 75L;
	private static final float GPS_MIN_DISTANCE_M = 0f;
	private static final long GPS_STALE_MS = 5_000L;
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
	private final Handler mainHandler = new Handler(Looper.getMainLooper());

	private final Object lock = new Object();
	private final Set<Integer> activeActivityTokens = new HashSet<>();
	private volatile boolean carMode;
	private boolean locationUpdatesActive;
	private boolean bootRecovered;

	@Nullable
	private WeakReference<TelemetryListener> listenerRef;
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
	private int currentSensorDelay = -1;
	private volatile boolean imuEnabled = true;
	private boolean hasHwLinAcc;
	private boolean hasHwGameRot;
	private boolean hasHwCompassRot;
	private boolean hasBarometer;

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
				mainHandler.postDelayed(this, 1000L);
			}
		}
	};

	private final Runnable fastPushLoop = new Runnable() {
		@Override
		public void run() {
			if (!cockpitVisible) return;
			boolean pushNow;
			synchronized (lock) {
				pushNow = fastPushDirty || (System.currentTimeMillis() - lastFastPushMs) >= 500L;
				if (pushNow) {
					fastPushDirty = false;
					lastFastPushMs = System.currentTimeMillis();
				}
			}
			if (pushNow) {
				pushFastSensorFrameIfVisible();
			}
			if (cockpitVisible) {
				mainHandler.postDelayed(this, FAST_PUSH_INTERVAL_MS);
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

	private CockpitTelemetryEngine(@NonNull Context ctx) {
		this.appCtx = ctx.getApplicationContext();
		this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
		this.imuEnabled = prefs.getBoolean(KEY_IMU_ENABLED, true);
		this.mountYawLocked = prefs.getBoolean(KEY_IMU_YAW_LOCKED, false);
		if (this.mountYawLocked) {
			this.mountYawRad = Double.longBitsToDouble(prefs.getLong(KEY_IMU_YAW_RAD, 0L));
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

	private void onActivityActiveInternal(int activityToken, boolean isCarMode) {
		mainHandler.post(() -> {
			synchronized (lock) {
				activeActivityTokens.add(activityToken);
				if (isCarMode) this.carMode = true;
			}
			recoverPersistedTripOnStart();
			startLocationUpdatesInternal();
		});
	}

	private void onActivityDestroyedInternal(int activityToken) {
		flushActiveTripNow();
		mainHandler.post(() -> {
			boolean shouldStop;
			synchronized (lock) {
				activeActivityTokens.remove(activityToken);
				shouldStop = activeActivityTokens.isEmpty();
			}
			if (shouldStop) {
				stopLocationUpdatesInternal();
			}
		});
	}

	public void attachListener(@Nullable TelemetryListener listener, boolean isCarMode) {
		synchronized (lock) {
			this.listenerRef = (listener != null) ? new WeakReference<>(listener) : null;
			if (isCarMode) this.carMode = true;
		}
		recoverPersistedTripOnStart();
		mainHandler.post(this::startLocationUpdatesInternal);
	}

	public void detachListener(@Nullable TelemetryListener listener) {
		synchronized (lock) {
			if (listenerRef != null && (listener == null || listenerRef.get() == listener)) {
				listenerRef = null;
			}
			cockpitVisible = false;
		}
	}

	public void setCockpitVisible(boolean visible) {
		this.cockpitVisible = visible;
		mainHandler.post(() -> {
			if (visible) {
				startLocationUpdatesInternal();
				syncSensorRegistrationInternal();
				notifyListenerIfVisible();
				pushFastSensorFrameIfVisible();
				mainHandler.removeCallbacks(fastPushLoop);
				mainHandler.postDelayed(fastPushLoop, FAST_PUSH_INTERVAL_MS);
			} else {
				mainHandler.removeCallbacks(fastPushLoop);
				syncSensorRegistrationInternal();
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
			} else {
				hasMountUp = false;
				hasZeroUp = false;
			}
			mountYawRad = 0.0;
			mountYawLocked = false;
			yawSinSum = 0.0;
			yawCosSum = 0.0;
			yawAlignSamples = 0;
			phoneDisturbed = false;
			disturbedUntilMs = 0L;
			curPitchDeg = 0.0;
			curRollDeg = 0.0;
			imuModeCode = (imuEnabled && hasHwGameRot) ? 1 : 0;
			fastPushDirty = true;
		}
		prefs.edit().remove(KEY_IMU_YAW_RAD).putBoolean(KEY_IMU_YAW_LOCKED, false).apply();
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
		mainHandler.post(this::syncSensorRegistrationInternal);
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

		boolean registered = false;
		if (fine) {
			registered |= registerProviderSafe(lm, LocationManager.GPS_PROVIDER);
		}
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			registered |= registerProviderSafe(lm, LocationManager.FUSED_PROVIDER);
		}
		registered |= registerProviderSafe(lm, LocationManager.NETWORK_PROVIDER);
		if (!registered) {
			registered = registerProviderSafe(lm, LocationManager.PASSIVE_PROVIDER);
		}
		locationUpdatesActive = registered;
		if (registered) {
			mainHandler.removeCallbacks(dwellWatchdog);
			mainHandler.postDelayed(dwellWatchdog, 1000L);
			Location seed = getBestLastKnownLocation(lm, fine);
			if (seed != null) {
				handleLocationFix(seed, true);
			}
			syncSensorRegistrationInternal();
			Log.i("CockpitTelemetryEngine: native 2 Hz GPS/Fused + IMU sensor engine started");
		}
	}

	private void stopLocationUpdatesInternal() {
		mainHandler.removeCallbacks(fastPushLoop);
		unregisterSensorsInternal();
		if (!locationUpdatesActive) return;
		locationUpdatesActive = false;
		mainHandler.removeCallbacks(dwellWatchdog);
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

	private void syncSensorRegistrationInternal() {
		boolean driving;
		synchronized (lock) {
			driving = "driving".equals(tripState) || "arming".equals(tripState);
		}
		boolean wantSensors = cockpitVisible || (imuEnabled && driving);
		if (!wantSensors) {
			unregisterSensorsInternal();
			return;
		}
		int targetDelay = cockpitVisible ? SensorManager.SENSOR_DELAY_GAME : SensorManager.SENSOR_DELAY_UI;
		if (sensorsRegistered && currentSensorDelay == targetDelay) return;
		unregisterSensorsInternal();

		SensorManager sm = (SensorManager) appCtx.getSystemService(Context.SENSOR_SERVICE);
		if (sm == null) return;

		boolean any = false;
		Sensor linAcc = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
		if (linAcc != null && imuEnabled) {
			hasHwLinAcc = true;
			any |= sm.registerListener(sensorListener, linAcc, targetDelay);
		} else {
			hasHwLinAcc = false;
			Sensor rawAcc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
			if (rawAcc != null && imuEnabled) {
				any |= sm.registerListener(sensorListener, rawAcc, targetDelay);
			}
		}

		Sensor gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
		if (gameRot != null) {
			hasHwGameRot = true;
			any |= sm.registerListener(sensorListener, gameRot, targetDelay);
		} else {
			hasHwGameRot = false;
		}

		if (cockpitVisible) {
			Sensor rotVec = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
			if (rotVec != null) {
				hasHwCompassRot = true;
				any |= sm.registerListener(sensorListener, rotVec, SensorManager.SENSOR_DELAY_UI);
			} else {
				hasHwCompassRot = false;
			}
			Sensor pressure = sm.getDefaultSensor(Sensor.TYPE_PRESSURE);
			if (pressure != null) {
				hasBarometer = true;
				any |= sm.registerListener(sensorListener, pressure, SensorManager.SENSOR_DELAY_NORMAL);
			} else {
				hasBarometer = false;
			}
		}

		sensorsRegistered = any;
		currentSensorDelay = targetDelay;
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
		currentSensorDelay = -1;
		try {
			SensorManager sm = (SensorManager) appCtx.getSystemService(Context.SENSOR_SERVICE);
			if (sm != null) sm.unregisterListener(sensorListener);
		} catch (Exception ignored) {
		}
	}

	private void handleSensorEvent(@NonNull SensorEvent event) {
		int type = event.sensor.getType();
		long nowMs = System.currentTimeMillis();

		if (type == Sensor.TYPE_PRESSURE && event.values.length >= 1) {
			double hpa = event.values[0];
			if (hpa > 300.0 && hpa < 1100.0) {
				synchronized (lock) {
					hasBarometer = true;
					baroHpa = (baroHpa <= 0.0) ? hpa : (baroHpa * 0.85 + hpa * 0.15);
					double rawBaroAlt = 44330.0 * (1.0 - Math.pow(baroHpa / 1013.25, 0.1903));
					if (!hasBaroOffset) {
						baroAltOffsetM = lastAltM - rawBaroAlt;
						hasBaroOffset = true;
					}
					baroLiveAltM = rawBaroAlt + baroAltOffsetM;
					if (lastClimbSampleMs == 0L) {
						lastClimbSampleMs = nowMs;
						lastClimbAltM = baroLiveAltM;
					} else if ((nowMs - lastClimbSampleMs) >= 1500L) {
						double dtMin = (nowMs - lastClimbSampleMs) / 60000.0;
						double rate = (baroLiveAltM - lastClimbAltM) / Math.max(0.01, dtMin);
						climbRateMpm = climbRateMpm * 0.55 + Math.max(-250.0, Math.min(250.0, rate)) * 0.45;
						lastClimbAltM = baroLiveAltM;
						lastClimbSampleMs = nowMs;
					}
					fastPushDirty = true;
				}
			}
			return;
		}

		if (type == Sensor.TYPE_ROTATION_VECTOR) {
			try {
				SensorManager.getRotationMatrixFromVector(rotMatWorld, event.values);
				SensorManager.getOrientation(rotMatWorld, orientAngles);
				double azDeg = (Math.toDegrees(orientAngles[0]) + 360.0) % 360.0;
				synchronized (lock) {
					if (!hasHwCompassVal) {
						hwCompassDeg = azDeg;
						hasHwCompassVal = true;
					} else {
						double diff = azDeg - hwCompassDeg;
						if (diff > 180.0) diff -= 360.0;
						if (diff < -180.0) diff += 360.0;
						hwCompassDeg = (hwCompassDeg + diff * 0.22 + 360.0) % 360.0;
					}
					if (liveSpeedKmh < 8.0) {
						liveHeading = hwCompassDeg;
						headingSrcCode = 1;
						fastPushDirty = true;
					}
				}
			} catch (Exception ignored) {
			}
			return;
		}

		if (type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
			try {
				SensorManager.getRotationMatrixFromVector(rotMatGame, event.values);
				float ux = rotMatGame[6], uy = rotMatGame[7], uz = rotMatGame[8];
				float norm = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
				if (norm > 0.01f) {
					ux /= norm; uy /= norm; uz /= norm;
				}
				synchronized (lock) {
					upPhone[0] = ux; upPhone[1] = uy; upPhone[2] = uz;
					hasUpPhone = true;
					if (!hasMountUp) {
						System.arraycopy(upPhone, 0, mountUpPhone, 0, 3);
						hasMountUp = true;
					}
					if (!hasZeroUp) {
						System.arraycopy(upPhone, 0, zeroUpPhone, 0, 3);
						hasZeroUp = true;
					}
					double dotMount = clamp(ux * mountUpPhone[0] + uy * mountUpPhone[1] + uz * mountUpPhone[2], -1.0, 1.0);
					double tiltDiffDeg = Math.toDegrees(Math.acos(dotMount));
					if (tiltDiffDeg > 14.0) {
						phoneDisturbed = true;
						disturbedUntilMs = nowMs + 2500L;
						stableSinceMs = 0L;
						imuModeCode = 0;
					} else if (phoneDisturbed) {
						if (nowMs >= disturbedUntilMs) {
							if (stableSinceMs == 0L) {
								stableSinceMs = nowMs;
								System.arraycopy(upPhone, 0, mountUpPhone, 0, 3);
							} else if ((nowMs - stableSinceMs) >= 2500L) {
								phoneDisturbed = false;
								System.arraycopy(upPhone, 0, mountUpPhone, 0, 3);
								System.arraycopy(upPhone, 0, zeroUpPhone, 0, 3);
								hasZeroUp = true;
								mountYawLocked = false;
								yawSinSum = 0.0; yawCosSum = 0.0; yawAlignSamples = 0;
								imuModeCode = imuEnabled ? 1 : 0;
							}
						}
					} else {
						mountUpPhone[0] = mountUpPhone[0] * 0.996f + ux * 0.004f;
						mountUpPhone[1] = mountUpPhone[1] * 0.996f + uy * 0.004f;
						mountUpPhone[2] = mountUpPhone[2] * 0.996f + uz * 0.004f;
						float mn = (float) Math.sqrt(mountUpPhone[0]*mountUpPhone[0] + mountUpPhone[1]*mountUpPhone[1] + mountUpPhone[2]*mountUpPhone[2]);
						if (mn > 0.01f) { mountUpPhone[0] /= mn; mountUpPhone[1] /= mn; mountUpPhone[2] /= mn; }

						updatePitchAndRollLocked(ux, uy, uz);
						fastPushDirty = true;
					}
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

			synchronized (lock) {
				if (!imuEnabled || !hasUpPhone) return;
				double[] basis = computeHorizontalBasis(upPhone);
				double aFwd0 = ax * basis[0] + ay * basis[1] + az * basis[2];
				double aRight0 = ax * basis[3] + ay * basis[4] + az * basis[5];
				double aUp = ax * upPhone[0] + ay * upPhone[1] + az * upPhone[2];

				rawHorizFwd0 = rawHorizFwd0 * 0.72 + aFwd0 * 0.28;
				rawHorizRight0 = rawHorizRight0 * 0.72 + aRight0 * 0.28;

				if (!phoneDisturbed) {
					double vSq = (liveSpeedKmh < 2.0) ? 0.0 : Math.min(25.0, aUp * aUp);
					vertRmsSq = vertRmsSq * 0.90 + vSq * 0.10;
					double rms = Math.sqrt(vertRmsSq);
					curRoughness = clamp((rms / 3.2) * 100.0, 0.0, 100.0);
				}

				if (phoneDisturbed) {
					imuModeCode = 0;
					return;
				}

				if (mountYawLocked) {
					imuModeCode = 2;
					double c = Math.cos(mountYawRad);
					double s = Math.sin(mountYawRad);
					double lonG = clamp((rawHorizFwd0 * c + rawHorizRight0 * s) / 9.81, -0.95, 0.95);
					double latG = clamp((-rawHorizFwd0 * s + rawHorizRight0 * c) / 9.81, -0.95, 0.95);
					if (liveSpeedKmh < 2.5 && Math.abs(lonG) < 0.04 && Math.abs(latG) < 0.04) {
						lonG = 0.0; latG = 0.0;
					}
					curLonG = curLonG * 0.62 + lonG * 0.38;
					curLatG = curLatG * 0.62 + latG * 0.38;
					curTotalG = Math.sqrt(curLatG * curLatG + curLonG * curLonG);
					if (curTotalG < 0.025 && liveSpeedKmh < 2.5) {
						curLonG = 0.0; curLatG = 0.0; curTotalG = 0.0;
					}
					if (liveSpeedKmh >= 5.0 && curTotalG > peakG && curTotalG <= 1.2) {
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
		double[] basis = computeHorizontalBasis(zeroUpPhone);
		double c = Math.cos(mountYawRad);
		double s = Math.sin(mountYawRad);
		double fx = basis[0] * c + basis[3] * s;
		double fy = basis[1] * c + basis[4] * s;
		double fz = basis[2] * c + basis[5] * s;
		double rx = -basis[0] * s + basis[3] * c;
		double ry = -basis[1] * s + basis[4] * c;
		double rz = -basis[2] * s + basis[5] * c;

		double sinPitch = clamp(ux * fx + uy * fy + uz * fz, -0.7, 0.7);
		double sinRoll = clamp(ux * rx + uy * ry + uz * rz, -0.7, 0.7);
		double rawPitch = Math.toDegrees(Math.asin(sinPitch));
		double rawRoll = Math.toDegrees(Math.asin(sinRoll));
		curPitchDeg = curPitchDeg * 0.80 + rawPitch * 0.20;
		curRollDeg = curRollDeg * 0.80 + rawRoll * 0.20;
	}

	@NonNull
	private static double[] computeHorizontalBasis(@NonNull float[] up) {
		double ux = up[0], uy = up[1], uz = up[2];
		double rx = 0.0, ry = (Math.abs(uy) < 0.85) ? 1.0 : 0.0, rz = (Math.abs(uy) < 0.85) ? 0.0 : -1.0;
		double dot = rx * ux + ry * uy + rz * uz;
		double fx = rx - dot * ux;
		double fy = ry - dot * uy;
		double fz = rz - dot * uz;
		double fn = Math.sqrt(fx * fx + fy * fy + fz * fz);
		if (fn < 1e-4) { fx = 1.0; fy = 0.0; fz = 0.0; fn = 1.0; }
		fx /= fn; fy /= fn; fz /= fn;
		double rgtX = fy * uz - fz * uy;
		double rgtY = fz * ux - fx * uz;
		double rgtZ = fx * uy - fy * ux;
		return new double[]{fx, fy, fz, rgtX, rgtY, rgtZ};
	}

	private static double clamp(double v, double lo, double hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	@SuppressLint("MissingPermission")
	private boolean registerProviderSafe(@NonNull LocationManager lm, @NonNull String provider) {
		try {
			if (lm.getProvider(provider) == null) return false;
			lm.requestLocationUpdates(
					provider,
					GPS_UPDATE_INTERVAL_MS,
					GPS_MIN_DISTANCE_M,
					locationListener,
					Looper.getMainLooper());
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
			if ("driving".equals(tripState)) {
				boolean isUrbanJam = (tripJamCount >= 2)
						|| (tripSec >= 120.0 && (tripKm / Math.max(0.03, tripSec / 3600.0)) < 22.0);
				double dwellLimitSec = isUrbanJam ? 360.0 : 300.0; // 5m normal, 6m urban traffic jam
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
		if (changed) {
			notifyListenerIfVisible();
		}
	}

	private void handleLocationFix(@NonNull Location loc, boolean isSeed) {
		long nowMs = System.currentTimeMillis();
		synchronized (lock) {
			Location prev = this.lastLocation;
			if (!isSeed && prev != null
					&& LocationManager.GPS_PROVIDER.equals(prev.getProvider())
					&& !LocationManager.GPS_PROVIDER.equals(loc.getProvider())
					&& (loc.getTime() - prev.getTime()) < 4000L) {
				return;
			}

			double dtSec = (!isSeed && lastFixWallMs > 0L)
					? Math.max(0.5, Math.min(30.0, (nowMs - lastFixWallMs) / 1000.0))
					: 1.0;
			if (!isSeed) lastFixWallMs = nowMs;

			double lat = loc.getLatitude();
			double lon = loc.getLongitude();
			float acc = loc.hasAccuracy() ? loc.getAccuracy() : 999f;
			double rawSpeed = loc.hasSpeed() ? Math.max(0.0, loc.getSpeed() * 3.6) : 0.0;
			double dKmRaw = hasLastTripCoord ? haversineKm(lastTripLat, lastTripLon, lat, lon) : 0.0;
			double impliedKmh = dtSec > 0 ? (dKmRaw / (dtSec / 3600.0)) : 0.0;
			boolean isSpike = !isSeed && dKmRaw > 0.08 && impliedKmh > 250.0;

			// 1) ZERO-LAG LIVE SPEED for Cockpit Speedometer (responds immediately down to 0.5 km/h)
			double rawLive = isSpike
					? liveSpeedKmh
					: (rawSpeed >= 0.5 ? rawSpeed : (acc <= 50f && dKmRaw >= 0.005 && impliedKmh <= 240.0 ? impliedKmh : 0.0));
			if (rawLive < 0.5) rawLive = 0.0;
			liveSpeedKmh = isSeed ? rawLive : (liveSpeedKmh * 0.20 + rawLive * 0.80);
			if (liveSpeedKmh < 0.5) liveSpeedKmh = 0.0;

			// 2) DRIFT-PROOF SMOOTHED SPEED for 3-Stage Trip Logger (unchanged accuracy protection)
			double effSpeed = isSpike
					? smoothSpeedKmh
					: (rawSpeed >= 1.5 ? rawSpeed : (acc <= 45f && dKmRaw >= 0.010 && impliedKmh <= 240.0 ? impliedKmh : 0.0));
			double cleanSpeed = effSpeed < 1.5 ? 0.0 : effSpeed;
			smoothSpeedKmh = isSeed ? cleanSpeed : (smoothSpeedKmh * 0.45 + cleanSpeed * 0.55);
			double smSpeed = smoothSpeedKmh;
			boolean validStep = !isSeed && !isSpike && hasLastTripCoord && acc <= 75f && dKmRaw >= 0.003 && dKmRaw <= 3.0 && impliedKmh <= 250.0;

			// 3) G-Force, GPS-Assisted IMU Mount Auto-Alignment, Eco Score & 0-100 Timer
			if (!isSeed && dtSec >= 0.35) {
				double curHdg = (loc.hasBearing() && liveSpeedKmh >= 4.0) ? loc.getBearing() : lastHeading;
				double dSpdMs = ((liveSpeedKmh - prevGSpeedKmh) / 3.6) / dtSec;
				double dHdg = curHdg - prevGHeading;
				if (dHdg > 180.0) dHdg -= 360.0;
				if (dHdg < -180.0) dHdg += 360.0;
				double gpsLatG = clamp((liveSpeedKmh / 3.6) * ((dHdg / dtSec) * Math.PI / 180.0) / 9.81, -0.95, 0.95);
				double gpsLonG = clamp(dSpdMs / 9.81, -0.95, 0.95);
				double gpsTotalG = Math.sqrt(gpsLatG * gpsLatG + gpsLonG * gpsLonG);

				if (imuEnabled && hasUpPhone && !phoneDisturbed
						&& liveSpeedKmh >= 12.0 && Math.abs(dHdg / dtSec) < 4.5 && Math.abs(dSpdMs) >= 0.85) {
					double hMag = Math.hypot(rawHorizFwd0, rawHorizRight0);
					if (hMag >= 0.65) {
						double sign = dSpdMs >= 0.0 ? 1.0 : -1.0;
						double obsYaw = Math.atan2(sign * rawHorizRight0, sign * rawHorizFwd0);
						yawSinSum = yawSinSum * 0.82 + Math.sin(obsYaw);
						yawCosSum = yawCosSum * 0.82 + Math.cos(obsYaw);
						yawAlignSamples++;
						if (yawAlignSamples >= 3) {
							mountYawRad = Math.atan2(yawSinSum, yawCosSum);
							if (!mountYawLocked) {
								mountYawLocked = true;
								imuModeCode = 2;
								prefs.edit()
										.putLong(KEY_IMU_YAW_RAD, Double.doubleToRawLongBits(mountYawRad))
										.putBoolean(KEY_IMU_YAW_LOCKED, true)
										.apply();
							}
						}
					}
				}

				if (imuModeCode != 2) {
					curLatG = gpsLatG;
					curLonG = gpsLonG;
					curTotalG = gpsTotalG;
					if (gpsTotalG > peakG) peakG = Math.round(gpsTotalG * 100.0) / 100.0;
					if (liveSpeedKmh >= 10.0) {
						if (gpsLonG <= -0.38 && (nowMs - lastHarshBrakeMs) > 3000L) {
							harshBrakeCount++; lastHarshBrakeMs = nowMs;
						} else if (gpsLonG >= 0.32 && (nowMs - lastHardAccelMs) > 3000L) {
							hardAccelCount++; lastHardAccelMs = nowMs;
						}
					}
				}

				double activeG = (imuModeCode == 2) ? curTotalG : gpsTotalG;
				if (liveSpeedKmh >= 10.0) {
					double deltaEco = activeG > 0.35 ? -0.6 : 0.14;
					ecoScore = clamp(ecoScore + deltaEco, 40.0, 100.0);
				}
				prevGSpeedKmh = liveSpeedKmh;
				prevGHeading = curHdg;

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
			if (!isSeed && !isSpike && acc <= 60f && !"driving".equals(tripState)) {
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
				if (smSpeed < 7.0 && acc <= 65f) {
					lastStationaryLat = lat;
					lastStationaryLon = lon;
					lastStationaryPlace = placeNow;
					hasStationaryCoord = true;
					tripStartLat = lat;
					tripStartLon = lon;
					tripStartPlace = placeNow;
					hasTripStart = true;
				} else if (smSpeed >= armThreshold && acc <= 75f) {
					enterArmingFromRingLocked(lat, lon, dKmRaw, dtSec, validStep, placeNow);
				}
			} else if ("arming".equals(tripState)) {
				if (validStep) {
					armKm += dKmRaw;
					if (armPoints.isEmpty() || haversineKm(armPoints.get(armPoints.size() - 1)[0], armPoints.get(armPoints.size() - 1)[1], lat, lon) >= 0.035) {
						armPoints.add(new double[]{lat, lon});
					}
				}
				if (smSpeed >= (carMode ? 11.0 : 15.0)) {
					armSec += dtSec;
					armLowSpeedSec = 0.0;
				} else if (smSpeed < 7.0) {
					armLowSpeedSec += dtSec;
				}
				double dispKm = hasArmStart ? haversineKm(armStartLat, armStartLon, lat, lon) : 0.0;
				double effKm = Math.max(armKm, dispKm);
				boolean notDrift = dispKm >= 0.060 && (effKm <= 0.01 || (dispKm / effKm) >= 0.35);
				boolean confirmed = notDrift && (
						(smSpeed >= 26.0 && armSec >= 2.5 && dispKm >= 0.060) ||
						(smSpeed >= 18.0 && armSec >= 4.0 && dispKm >= 0.075) ||
						(carMode && smSpeed >= 15.0 && armSec >= 3.5 && dispKm >= 0.070) ||
						(carMode && armSec >= 12.0 && dispKm >= 0.140 && smSpeed >= 8.0)
				);

				if (confirmed) {
					tripState = "driving";
					mainHandler.post(this::syncSensorRegistrationInternal);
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
				} else if (armLowSpeedSec >= 16.0) {
					resetTripLocked(lat, lon, placeNow);
				}
			} else if ("driving".equals(tripState)) {
				if (validStep) {
					tripKm += dKmRaw;
					tripSec += dtSec;
					if (tripPoints.isEmpty() || haversineKm(tripPoints.get(tripPoints.size() - 1)[0], tripPoints.get(tripPoints.size() - 1)[1], lat, lon) >= 0.09) {
						tripPoints.add(new double[]{lat, lon});
						if (tripPoints.size() > 90) {
							decimateInPlace(tripPoints, 48);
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
					tripIdleSec += dtSec;
					if (!tripParkedFlushed) {
						tripParkedFlushed = true;
						checkpointActiveTripLocked(true);
					}
				}
			}

			if (acc <= 75f || !hasLastTripCoord) {
				lastTripLat = lat;
				lastTripLon = lon;
				hasLastTripCoord = true;
			}

			this.lastLocation = loc;
			this.lastLat = lat;
			this.lastLon = lon;
			this.lastAccuracy = acc;
			this.lastSpeedKmh = cleanSpeed;
			if (loc.hasAltitude()) {
				this.lastAltM = loc.getAltitude();
				if (hasBarometer && baroHpa > 300.0 && acc <= 35f) {
					double rawBaroAlt = 44330.0 * (1.0 - Math.pow(baroHpa / 1013.25, 0.1903));
					double targetOff = this.lastAltM - rawBaroAlt;
					baroAltOffsetM = hasBaroOffset ? (baroAltOffsetM * 0.90 + targetOff * 0.10) : targetOff;
					hasBaroOffset = true;
					baroLiveAltM = rawBaroAlt + baroAltOffsetM;
				}
			}
			if (loc.hasBearing() && (liveSpeedKmh >= 4.0 || isSeed)) {
				this.lastHeading = loc.getBearing();
			}
			if (loc.hasBearing() && liveSpeedKmh >= 8.0) {
				this.liveHeading = loc.getBearing();
				this.headingSrcCode = 0;
			} else if (hasHwCompassVal) {
				this.liveHeading = hwCompassDeg;
				this.headingSrcCode = 1;
			} else {
				this.liveHeading = this.lastHeading;
				this.headingSrcCode = 0;
			}
			this.gpsLive = true;
			this.fastPushDirty = true;
		}

		maybeReverseGeocode(loc);
		notifyListenerIfVisible();
		pushFastSensorFrameIfVisible();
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

	private void recoverPersistedTripOnStart() {
		synchronized (lock) {
			if (bootRecovered) return;
			bootRecovered = true;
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
				boolean shouldFinalize = ageMs >= 45_000L || (lastSpd < 5.0 && ageMs >= 10_000L);

				if (shouldFinalize) {
					rec.put("inProgress", false);
					rec.put("autoSaved", true);
					enqueueCompletedTripLocked(rec);
					prefs.edit().remove(KEY_NATIVE_ACTIVE_TRIP).apply();
					Log.i("CockpitTelemetryEngine: recovered & finalized pre-saved trip " + id);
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
					Log.i("CockpitTelemetryEngine: seamlessly resumed active trip " + id);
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
		} catch (Exception ex) {
			Log.w(ex, "CockpitTelemetryEngine: failed enqueueing completed trip");
		}
	}

	@NonNull
	public String consumeCompletedTripsJson() {
		synchronized (lock) {
			String raw = prefs.getString(KEY_NATIVE_COMPLETED_TRIPS, "[]");
			if (raw == null || raw.isEmpty() || "[]".equals(raw)) return "[]";
			prefs.edit().remove(KEY_NATIVE_COMPLETED_TRIPS).apply();
			return raw;
		}
	}

	private boolean hasCompletedTripsLocked() {
		String raw = prefs.getString(KEY_NATIVE_COMPLETED_TRIPS, "");
		return raw != null && raw.length() > 2;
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

			List<double[]> pts = new ArrayList<>();
			if (tripPoints.size() >= 2) {
				pts.addAll(tripPoints);
				decimateInPlace(pts, MAX_STORED_POINTS);
			} else {
				pts.add(new double[]{sLat, sLon});
				pts.add(new double[]{eLat, eLon});
			}
			pts.set(0, new double[]{sLat, sLon});
			pts.set(pts.size() - 1, new double[]{eLat, eLon});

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

	@NonNull
	public String buildFastSensorArgs() {
		synchronized (lock) {
			double altOut = (hasBarometer && hasBaroOffset) ? baroLiveAltM : lastAltM;
			double elNow = (perfStateCode == 2 && perfStartMs > 0L)
					? Math.max(0.0, (System.currentTimeMillis() - perfStartMs) / 1000.0)
					: perfElapsedSec;
			return String.format(Locale.US,
					"%.2f,%.1f,%.3f,%.3f,%.3f,%.2f,%d,%.1f,%.1f,%.0f,%.1f,%.1f,%.1f,%d,%d,%d,%.1f,%.1f,%.1f,%.1f,%d,%d,%d",
					liveSpeedKmh,
					liveHeading,
					curLatG,
					curLonG,
					curTotalG,
					peakG,
					Math.round(ecoScore),
					curPitchDeg,
					curRollDeg,
					curRoughness,
					baroHpa,
					altOut,
					climbRateMpm,
					harshBrakeCount,
					hardAccelCount,
					perfStateCode,
					perf060Sec,
					perf0100Sec,
					perfBest0100Sec,
					elNow,
					imuModeCode,
					hasBarometer ? 1 : 0,
					headingSrcCode);
		}
	}

	private void pushFastSensorFrameIfVisible() {
		if (!cockpitVisible) return;
		TelemetryListener l;
		String args;
		synchronized (lock) {
			l = (listenerRef != null) ? listenerRef.get() : null;
			if (l == null) return;
			args = buildFastSensorArgs();
		}
		l.onFastSensorFrame(args);
	}

	private void notifyListenerIfVisible() {
		if (!cockpitVisible) return;
		TelemetryListener l;
		String json;
		boolean hasCompleted;
		synchronized (lock) {
			l = (listenerRef != null) ? listenerRef.get() : null;
			if (l == null) return;
			json = buildTelemetrySnapshotJson();
			hasCompleted = hasCompletedTripsLocked();
		}
		l.onTelemetryUpdated(json, hasCompleted);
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
