package id.nizwar.screen_capture_event;

import android.Manifest;
import android.content.ContentResolver;
import android.content.pm.PackageManager;
import android.os.Build;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.flutter.embedding.engine.plugins.FlutterPlugin;
import io.flutter.embedding.engine.plugins.activity.ActivityAware;
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.MethodChannel.MethodCallHandler;
import io.flutter.plugin.common.MethodChannel.Result;

/**
 * ScreenCaptureEventPlugin
 */
public class ScreenCaptureEventPlugin implements FlutterPlugin, MethodCallHandler, ActivityAware {
    static int SCREEN_CAPTURE_PERMISSION = 101;
    private static final long COALESCE_MS = 300L;
    private static final long RECENT_WINDOW_MS = 3000L;
    private static final long DUPLICATE_WINDOW_MS = 1500L;
    private static final int MAX_RECENT_KEYS = 80;

    private MethodChannel channel;
    private ActivityPluginBinding activityPluginBinding;
    private ContentResolver contentResolver;
    private ContentObserver screenshotObserver;
    private HandlerThread observerThread;
    private Handler observerHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> recentKeys = new LinkedHashSet<>();
    private boolean isWatching = false;
    private long lastDispatchTsMs = 0L;
    @Nullable
    private Uri pendingUri;
    private final Runnable scanRunnable = () -> processMediaStoreChange(pendingUri);


    @Override
    public void onAttachedToEngine(@NonNull FlutterPluginBinding flutterPluginBinding) {
        channel = new MethodChannel(flutterPluginBinding.getBinaryMessenger(), "screencapture_method");
        channel.setMethodCallHandler(this);
    }


    @Override
    public void onMethodCall(@NonNull MethodCall call, @NonNull Result result) {

        switch (call.method) {
            case "prevent_screenshot":
                if (activityPluginBinding == null) {
                    result.error("NO_ACTIVITY", "Activity is not attached", null);
                    return;
                }
                if ((boolean) call.arguments) {
                    activityPluginBinding.getActivity()
                            .getWindow()
                            .addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                } else {
                    activityPluginBinding.getActivity()
                            .getWindow()
                            .clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                }
                result.success(null);
                break;
            case "isRecording":
                // Kept for API compatibility. Recording detection is intentionally disabled.
                result.success(false);
                break;
            case "request_permission":
                if (activityPluginBinding == null) {
                    result.error("NO_ACTIVITY", "Activity is not attached", null);
                    return;
                }
                String permission = Build.VERSION.SDK_INT >= 33
                        ? Manifest.permission.READ_MEDIA_IMAGES
                        : Manifest.permission.READ_EXTERNAL_STORAGE;
                if (ContextCompat.checkSelfPermission(activityPluginBinding.getActivity(), permission)
                        != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(
                            activityPluginBinding.getActivity(),
                            new String[]{permission},
                            SCREEN_CAPTURE_PERMISSION
                    );
                }
                result.success(null);
                break;
            case "watch":
                startScreenshotObserver();
                result.success(null);
                break;
            case "dispose":
                stopScreenshotObserver();
                result.success(null);
                break;
            default:
                result.notImplemented();
        }
    }

    private void startScreenshotObserver() {
        if (activityPluginBinding == null || isWatching) return;
        contentResolver = activityPluginBinding.getActivity().getContentResolver();
        observerThread = new HandlerThread("sce-media-observer");
        observerThread.start();
        observerHandler = new Handler(observerThread.getLooper());
        screenshotObserver = new ContentObserver(observerHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri) {
                onMediaStoreChanged(uri);
            }

            @Override
            public void onChange(boolean selfChange) {
                onMediaStoreChanged(null);
            }
        };
        contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                screenshotObserver
        );
        isWatching = true;
    }

    private void stopScreenshotObserver() {
        isWatching = false;
        if (contentResolver != null && screenshotObserver != null) {
            try {
                contentResolver.unregisterContentObserver(screenshotObserver);
            } catch (Exception ignored) {
            }
        }
        screenshotObserver = null;
        contentResolver = null;
        if (observerThread != null) {
            observerThread.quitSafely();
            observerThread = null;
        }
        observerHandler = null;
        recentKeys.clear();
        lastDispatchTsMs = 0L;
        pendingUri = null;
    }

    private void onMediaStoreChanged(@Nullable Uri uri) {
        if (observerHandler == null) return;
        if (!isRelevantImageUri(uri)) return;
        pendingUri = uri;
        observerHandler.removeCallbacks(scanRunnable);
        observerHandler.postDelayed(scanRunnable, COALESCE_MS);
    }

    private void processMediaStoreChange(@Nullable Uri uri) {
        long nowMs = System.currentTimeMillis();
        ScreenshotEntry latest = queryImage(uri);
        if (latest == null) return;
        if (!isLikelyScreenshot(latest)) return;
        if (!isRecentEnough(latest, nowMs)) return;
        if (!shouldDispatch(latest, nowMs)) return;

        final String payload = latest.contentUri.toString();
        mainHandler.post(() -> {
            if (channel != null) {
                channel.invokeMethod("screenshot", payload);
            }
        });
    }

    @Nullable
    private ScreenshotEntry queryImage(@Nullable Uri uri) {
        ScreenshotEntry byUri = queryByUri(uri);
        if (byUri != null) return byUri;
        return queryLatestImage();
    }

    @Nullable
    private ScreenshotEntry queryByUri(@Nullable Uri uri) {
        if (contentResolver == null || uri == null) return null;
        return queryImageInternal(uri, null);
    }

    @Nullable
    private ScreenshotEntry queryLatestImage() {
        if (contentResolver == null) return null;
        return queryImageInternal(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Images.Media.DATE_ADDED + " DESC, " + MediaStore.Images.Media._ID + " DESC"
        );
    }

    @Nullable
    private ScreenshotEntry queryImageInternal(@NonNull Uri uri, @Nullable String sortOrder) {
        if (contentResolver == null) return null;
        String[] projection = buildProjection();
        Cursor cursor = null;
        try {
            cursor = contentResolver.query(
                    uri,
                    projection,
                    null,
                    null,
                    sortOrder
            );
            if (cursor == null || !cursor.moveToFirst()) return null;

            long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
            long dateAddedSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED));
            int nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
            String displayName = nameIdx >= 0 ? cursor.getString(nameIdx) : "";
            int relativePathIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH);
            String relativePath = relativePathIdx >= 0 ? cursor.getString(relativePathIdx) : "";

            Uri contentUri = Uri.withAppendedPath(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    String.valueOf(id)
            );
            return new ScreenshotEntry(id, dateAddedSec, displayName, relativePath, contentUri);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private boolean isLikelyScreenshot(@NonNull ScreenshotEntry entry) {
        String name = safeLower(entry.displayName);
        String relativePath = safeLower(entry.relativePath);
        return name.contains("screenshot")
                || name.contains("screen_shot")
                || name.contains("screen capture")
                || name.contains("截屏")
                || name.contains("截图")
                || relativePath.contains("screenshot")
                || relativePath.contains("screenshots")
                || relativePath.contains("screen_shot")
                || relativePath.contains("screen capture");
    }

    private boolean isRecentEnough(@NonNull ScreenshotEntry entry, long nowMs) {
        long tsMs = entry.dateAddedSec * 1000L;
        return tsMs > 0 && (nowMs - tsMs) <= RECENT_WINDOW_MS;
    }

    private boolean shouldDispatch(@NonNull ScreenshotEntry entry, long nowMs) {
        if (nowMs - lastDispatchTsMs < DUPLICATE_WINDOW_MS) return false;
        long tsMs = entry.dateAddedSec * 1000L;
        String key = entry.id + ":" + tsMs;
        if (recentKeys.contains(key)) return false;
        recentKeys.add(key);
        trimRecentKeys();
        lastDispatchTsMs = nowMs;
        return true;
    }

    private boolean isRelevantImageUri(@Nullable Uri uri) {
        if (uri == null) return true;
        String s = uri.toString().toLowerCase(Locale.US);
        String imageRoot = MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString().toLowerCase(Locale.US);
        return s.startsWith(imageRoot) || s.contains("/images/");
    }

    private String[] buildProjection() {
        List<String> fields = new ArrayList<>();
        fields.add(MediaStore.Images.Media._ID);
        fields.add(MediaStore.Images.Media.DATE_ADDED);
        fields.add(MediaStore.Images.Media.DISPLAY_NAME);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fields.add(MediaStore.Images.Media.RELATIVE_PATH);
        }
        return fields.toArray(new String[0]);
    }

    private void trimRecentKeys() {
        if (recentKeys.size() <= MAX_RECENT_KEYS) return;
        Iterator<String> iterator = recentKeys.iterator();
        while (recentKeys.size() > MAX_RECENT_KEYS && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    @Override
    public void onDetachedFromEngine(@NonNull FlutterPluginBinding binding) {
        stopScreenshotObserver();
        if (channel != null) {
            channel.setMethodCallHandler(null);
            channel = null;
        }
    }

    @Override
    public void onAttachedToActivity(@NonNull ActivityPluginBinding binding) {
        activityPluginBinding = binding;
    }

    @Override
    public void onDetachedFromActivityForConfigChanges() {
        stopScreenshotObserver();
        activityPluginBinding = null;
    }

    @Override
    public void onReattachedToActivityForConfigChanges(@NonNull ActivityPluginBinding binding) {
        activityPluginBinding = binding;
    }

    @Override
    public void onDetachedFromActivity() {
        stopScreenshotObserver();
        activityPluginBinding = null;
    }

    private String safeLower(@Nullable String value) {
        return value == null ? "" : value.toLowerCase(Locale.US);
    }

    private static final class ScreenshotEntry {
        final long id;
        final long dateAddedSec;
        final String displayName;
        final String relativePath;
        final Uri contentUri;

        ScreenshotEntry(
                long id,
                long dateAddedSec,
                String displayName,
                String relativePath,
                Uri contentUri
        ) {
            this.id = id;
            this.dateAddedSec = dateAddedSec;
            this.displayName = displayName;
            this.relativePath = relativePath;
            this.contentUri = contentUri;
        }
    }
}
