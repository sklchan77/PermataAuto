package my.app.permata.auto;
// [PERMATA_VER] CW-v1.0 | 2026-12-22 | Android Auto 18.3+ & Android 17 Car Widget (2x2 compact RemoteViews): live speed, active trip distance/duration, 24 Solar Term, location, and zero-overhead idle guard

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.widget.RemoteViews;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Calendar;
import java.util.Locale;

import my.app.permata.R;
import my.app.permata.ui.activity.MainActivity;
import my.app.utils.log.Log;

/**
 * Compact 2x2 Android Auto 18.3+ Car Widget & Android Home Screen Widget.
 * Sized to 110dp x 110dp (2x2 target cells) with horizontal|vertical resize so
 * Android Auto accepts it cleanly for both dashboard compact and expanded panels.
 */
public class PermataCarWidgetProvider extends AppWidgetProvider {
	public static final String MODULE_VER = "CW-v1.0";
	private static final long MIN_PUSH_INTERVAL_MS = 2000L;
	private static final long WIDGET_COUNT_RECHECK_MS = 15_000L;

	private static volatile int cachedWidgetCount = -1;
	private static volatile long lastWidgetCountCheckMs = 0L;
	private static volatile long lastPushUptimeMs = 0L;
	private static volatile double lastSpeedKmh = 0.0;
	private static volatile double lastTripKm = 0.0;
	private static volatile double lastTripSec = 0.0;
	private static volatile String lastTripState = "idle";
	private static volatile String lastPlaceName = "";

	// Standard 24 Solar Terms approximate Gregorian start dates (month 1-12, day 1-31)
	private static final int[][] SOLAR_DATES = {
			{1, 5},  {1, 20}, {2, 4},  {2, 19}, {3, 5},  {3, 20},
			{4, 4},  {4, 20}, {5, 5},  {5, 21}, {6, 5},  {6, 21},
			{7, 7},  {7, 22}, {8, 7},  {8, 23}, {9, 7},  {9, 23},
			{10, 8}, {10, 23},{11, 7}, {11, 22},{12, 7}, {12, 21}
	};
	private static final String[] SOLAR_LABELS = {
			"小寒 • Minor Cold", "大寒 • Major Cold", "立春 • Start of Spring", "雨水 • Rain Water",
			"惊蛰 • Insects Awaken", "春分 • Vernal Equinox", "清明 • Pure Brightness", "谷雨 • Grain Rain",
			"立夏 • Start of Summer", "小满 • Grain Buds", "芒种 • Grain in Ear", "夏至 • Summer Solstice",
			"小暑 • Minor Heat", "大暑 • Major Heat", "立秋 • Start of Autumn", "处暑 • End of Heat",
			"白露 • White Dew", "秋分 • Autumn Equinox", "寒露 • Cold Dew", "霜降 • Frost Descent",
			"立冬 • Start of Winter", "小雪 • Minor Snow", "大雪 • Major Snow", "冬至 • Winter Solstice"
	};

	@Override
	public void onEnabled(Context context) {
		super.onEnabled(context);
		refreshWidgetCount(context);
		Log.i("[CAR_WIDGET][" + MODULE_VER + "] Permata Car Widget enabled");
	}

	@Override
	public void onDisabled(Context context) {
		super.onDisabled(context);
		cachedWidgetCount = 0;
		lastWidgetCountCheckMs = SystemClock.uptimeMillis();
		Log.i("[CAR_WIDGET][" + MODULE_VER + "] Permata Car Widget disabled (0 active)");
	}

	@Override
	public void onDeleted(Context context, int[] appWidgetIds) {
		super.onDeleted(context, appWidgetIds);
		refreshWidgetCount(context);
	}

	@Override
	public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
		super.onUpdate(context, appWidgetManager, appWidgetIds);
		if (appWidgetIds == null || appWidgetIds.length == 0) {
			cachedWidgetCount = 0;
			return;
		}
		cachedWidgetCount = appWidgetIds.length;
		lastWidgetCountCheckMs = SystemClock.uptimeMillis();
		RemoteViews views = buildRemoteViews(context, lastSpeedKmh, lastTripKm, lastTripSec, lastTripState, lastPlaceName);
		for (int id : appWidgetIds) {
			try {
				appWidgetManager.updateAppWidget(id, views);
			} catch (Throwable ignored) {}
		}
	}

	public static boolean hasActiveWidgets(@Nullable Context ctx) {
		if (ctx == null) return false;
		long now = SystemClock.uptimeMillis();
		int count = cachedWidgetCount;
		if (count < 0 || (now - lastWidgetCountCheckMs) >= WIDGET_COUNT_RECHECK_MS) {
			count = refreshWidgetCount(ctx);
		}
		return count > 0;
	}

	private static int refreshWidgetCount(@NonNull Context ctx) {
		try {
			AppWidgetManager mgr = AppWidgetManager.getInstance(ctx.getApplicationContext());
			if (mgr == null) {
				cachedWidgetCount = 0;
				lastWidgetCountCheckMs = SystemClock.uptimeMillis();
				return 0;
			}
			int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx.getApplicationContext(), PermataCarWidgetProvider.class));
			int n = (ids != null) ? ids.length : 0;
			cachedWidgetCount = n;
			lastWidgetCountCheckMs = SystemClock.uptimeMillis();
			return n;
		} catch (Throwable ignored) {
			cachedWidgetCount = 0;
			lastWidgetCountCheckMs = SystemClock.uptimeMillis();
			return 0;
		}
	}

	public static void pushTelemetry(@Nullable Context ctx,
									 double speedKmh,
									 double tripKm,
									 double tripSec,
									 @Nullable String tripState,
									 @Nullable String placeName,
									 boolean force) {
		if (ctx == null) return;
		String normState = (tripState != null && !tripState.isEmpty()) ? tripState : "idle";
		String normPlace = (placeName != null) ? placeName.trim() : "";

		boolean stateChanged = !normState.equals(lastTripState);
		lastSpeedKmh = Math.max(0.0, speedKmh);
		lastTripKm = Math.max(0.0, tripKm);
		lastTripSec = Math.max(0.0, tripSec);
		lastTripState = normState;
		if (!normPlace.isEmpty()) {
			lastPlaceName = normPlace;
		}

		long now = SystemClock.uptimeMillis();
		if (!force && !stateChanged && (now - lastPushUptimeMs) < MIN_PUSH_INTERVAL_MS) {
			return;
		}
		if (!hasActiveWidgets(ctx)) return;
		lastPushUptimeMs = now;

		try {
			Context appCtx = ctx.getApplicationContext();
			AppWidgetManager mgr = AppWidgetManager.getInstance(appCtx);
			if (mgr == null) return;
			ComponentName cn = new ComponentName(appCtx, PermataCarWidgetProvider.class);
			int[] ids = mgr.getAppWidgetIds(cn);
			if (ids == null || ids.length == 0) {
				cachedWidgetCount = 0;
				return;
			}
			cachedWidgetCount = ids.length;
			RemoteViews views = buildRemoteViews(appCtx, lastSpeedKmh, lastTripKm, lastTripSec, lastTripState, lastPlaceName);
			mgr.updateAppWidget(cn, views);
		} catch (Throwable ex) {
			Log.w(ex, "[CAR_WIDGET][" + MODULE_VER + "] Failed updating Car Widget");
		}
	}

	@NonNull
	private static RemoteViews buildRemoteViews(@NonNull Context ctx,
												double speedKmh,
												double tripKm,
												double tripSec,
												@NonNull String tripState,
												@NonNull String placeName) {
		RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.permata_car_widget);

		int displaySpeed = (int) Math.round(Math.max(0.0, speedKmh));
		rv.setTextViewText(R.id.widget_speed_value, String.valueOf(displaySpeed));

		String statusLabel;
		if ("driving".equals(tripState)) {
			statusLabel = (displaySpeed >= 3) ? "DRIVING" : "STOPPED";
		} else if ("arming".equals(tripState)) {
			statusLabel = "MOVING";
		} else {
			statusLabel = "PARKED";
		}
		rv.setTextViewText(R.id.widget_status_badge, statusLabel);

		String tripLine;
		if (tripKm >= 0.05 || tripSec >= 10.0) {
			int mins = Math.max(1, (int) Math.round(tripSec / 60.0));
			tripLine = String.format(Locale.US, "Trip %.1f km • %dm", tripKm, mins);
		} else {
			tripLine = "Cockpit Ready";
		}
		rv.setTextViewText(R.id.widget_trip_summary, tripLine);

		String solarTerm = resolveTodaySolarTermLabel();
		String footer = !placeName.isEmpty() ? (placeName + " • " + solarTerm) : solarTerm;
		rv.setTextViewText(R.id.widget_footer_info, footer);

		Intent launchIntent = new Intent(ctx, MainActivity.class);
		launchIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		PendingIntent pi = PendingIntent.getActivity(
				ctx, 0x5043, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
		rv.setOnClickPendingIntent(R.id.widget_root, pi);

		return rv;
	}

	@NonNull
	private static String resolveTodaySolarTermLabel() {
		Calendar cal = Calendar.getInstance();
		int m = cal.get(Calendar.MONTH) + 1;
		int d = cal.get(Calendar.DAY_OF_MONTH);
		int md = m * 100 + d;
		int idx = SOLAR_DATES.length - 1;
		for (int i = 0; i < SOLAR_DATES.length; i++) {
			int termMd = SOLAR_DATES[i][0] * 100 + SOLAR_DATES[i][1];
			if (md >= termMd) {
				idx = i;
			}
		}
		return SOLAR_LABELS[idx];
	}
}
