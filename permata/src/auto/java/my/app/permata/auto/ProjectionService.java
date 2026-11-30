package my.app.permata.auto;

import static android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
import static android.os.Build.VERSION.SDK_INT;

import android.app.Activity;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Bundle;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.log.Log;

public class ProjectionService extends Service {
	private static final String CAPTURE_INTENT = "CaptureIntent";
	public static final String ACTION_STOP_PROJECTION = "my.app.permata.ACTION_STOP_PROJECTION";
	private static Promise<MediaProjection> promise;

	static FutureSupplier<MediaProjection> start() {
		if (promise != null) promise.cancel();
		var p = promise = new Promise<>();
		p.thenRun(() -> {
			if (promise == p) promise = null;
		});
		var start = ProjectionActivity.start().onCompletion((i, err) -> {
			if (promise != p) return;
			if (err == null) {
				try {
					Log.i("Starting ProjectionService");
					var ctx = PermataApplication.get();
					var intent = new Intent(ctx, ProjectionService.class);
					var extras = new Bundle();
					extras.putParcelable(CAPTURE_INTENT, i);
					intent.putExtras(extras);
					if (SDK_INT >= VERSION_CODES.O) ctx.startForegroundService(intent);
					else ctx.startService(intent);
				} catch (Exception startErr) {
					// Patch: Handle Android 12+ Foreground Service restrictions
					if (SDK_INT >= VERSION_CODES.S && startErr instanceof ForegroundServiceStartNotAllowedException) {
						Log.e(startErr, "Foreground restriction blocked projection. App must be in foreground.");
						new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
							android.widget.Toast.makeText(PermataApplication.get(),
									"Please open the Permata app on your phone to start mirroring",
									android.widget.Toast.LENGTH_LONG).show();
						});
					} else {
						Log.e(startErr, "Failed to start ProjectionService");
					}
					promise = null;
					p.completeExceptionally(startErr);
				}
			} else {
				p.completeExceptionally(err);
			}
		});
		p.onCancel(start::cancel);
		return p;
	}

	static void stop() {
		if (promise != null) {
			promise.cancel();
			promise = null;
		}
		try {
			Log.i("Stopping ProjectionService");
			var ctx = PermataApplication.get();
			ctx.stopService(new Intent(ctx, ProjectionService.class));
		} catch (Exception err) {
			Log.d(err, "Failed to stop ProjectionService");
		}
	}

	@Override
	public void onCreate() {
		try {
			var chid = "PermataMirror";
			var name = getString(R.string.mirror_service_name);
			if (VERSION.SDK_INT >= VERSION_CODES.O) {
				var nmgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
				if (nmgr != null) {
					nmgr.createNotificationChannel(
							new NotificationChannel(chid, name, NotificationManager.IMPORTANCE_LOW));
				}
			}

			Intent stopIntent = new Intent(this, ProjectionService.class);
			stopIntent.setAction(ACTION_STOP_PROJECTION);
			PendingIntent stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE);

			var notif = new NotificationCompat.Builder(this, chid).setVisibility(
							NotificationCompat.VISIBILITY_PUBLIC).setSmallIcon(R.drawable.notification)
					.setContentTitle(name).setColorized(true).setPriority(NotificationCompat.PRIORITY_HIGH)
					.setShowWhen(false).setOnlyAlertOnce(true).setSilent(true)
					.addAction(R.drawable.shutdown, "Stop Mirroring", stopPendingIntent)
					.build();
			if (SDK_INT >= VERSION_CODES.Q) {
				startForeground(2, notif, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
			} else {
				startForeground(2, notif);
			}
		} catch (Exception err) {
			Log.e(err, "Failed to start foreground ProjectionService");
			var p = promise;
			promise = null;
			if (p != null) p.completeExceptionally(err);
			stopSelf();
		}
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent == null) {
			return START_NOT_STICKY;
		}
		if (ACTION_STOP_PROJECTION.equals(intent.getAction())) {
			Log.i("Emergency kill switch activated. Stopping projection and closing MirrorDisplay.");
			MirrorActivity.onManualShutdown();
			MirrorServiceFS.onManualShutdown();
			MirrorDisplay.close();
			stop();
			stopSelf();
			return START_NOT_STICKY;
		}

		var p = promise;
		if (p != null) {
			promise = null;
			var ex = intent.getExtras();
			Intent i = null;
			if (ex != null) {
				if (SDK_INT >= VERSION_CODES.TIRAMISU) i = ex.getParcelable(CAPTURE_INTENT, Intent.class);
				else i = (Intent) ex.get(CAPTURE_INTENT);
			}
			if (i != null) {
				Log.i("Creating MediaProjection: ", i);
				var mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
				try {
					p.complete(mpm != null ? mpm.getMediaProjection(Activity.RESULT_OK, i) : null);
				} catch (Exception err) {
					Log.e(err, "Failed to obtain MediaProjection");
					p.completeExceptionally(err);
					stopSelf();
				}
			} else {
				p.complete(null);
			}
		}
		return START_NOT_STICKY;
	}

	@Override
	public void onDestroy() {
		super.onDestroy();
		if (promise != null) {
			promise.cancel();
			promise = null;
		}
	}

	@Override
	public void onTaskRemoved(Intent rootIntent) {
		var app = PermataApplication.get();
		boolean activeCarOrMirrorSurface = (app != null && app.isConnectedToAuto())
				|| MirrorDisplay.hasActiveSurface()
				|| MirrorActivity.isForeground
				|| MirrorServiceFS.isScreenResumed;
		if (activeCarOrMirrorSurface) {
			Log.i("[LIFECYCLE_TELEMETRY] App swiped away from Recents, but Android Auto / Mirror surface is ACTIVE. Enforcing survival.");
			return;
		}

		Log.i("[LIFECYCLE_TELEMETRY] App swiped away with no active car surface. Closing MirrorDisplay and stopping ProjectionService.");
		MirrorDisplay.close();
		stop();
		stopSelf();
		super.onTaskRemoved(rootIntent);
	}

	@Nullable
	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}
}