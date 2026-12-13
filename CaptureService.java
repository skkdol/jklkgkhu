package com.skk.manga;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CaptureService extends Service {
    private static final int COLS = 36, ROWS = 64;
    private static final long STABLE_MS = 300;   // wait until scrolling stops
    private static final long MIN_GAP_MS = 1500;
    private static final long CONFIRM_MS = 350;  // a change must last this long
    private static final int CHANGED_PERCENT = 8; // smaller changes are ignored

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newCachedThreadPool();

    private WindowManager windows;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private OverlayView overlay;
    private TextView button;
    private WindowManager.LayoutParams buttonParams;

    private Bitmap frame;
    private int[] current;  // brightness grid of the latest frame
    private int[] reference; // grid of the page being translated or shown, else null
    private boolean[] mask = new boolean[COLS * ROWS]; // cells hidden under our own windows
    private int width, height;
    private long changedAt, requestedAt, blockedUntil;
    private boolean enabled = true, busy, checking;
    private volatile int generation;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            maybeTranslate();
            main.postDelayed(this, 100);
        }
    };

    // reset only if the screen is still different after a moment (ignores blinks and popups)
    private final Runnable confirmChange = () -> {
        checking = false;
        if (reference != null && differs(reference, current)) clear();
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (projection != null) return START_NOT_STICKY;
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("run", "번역 실행", NotificationManager.IMPORTANCE_LOW));
        Notification note = new Notification.Builder(this, "run")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("만화 번역 실행 중")
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, note);
        }

        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), (Intent) intent.getParcelableExtra("data"));
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf();
            }
        }, main);

        windows = getSystemService(WindowManager.class);
        addWindows();
        setupCapture();
        main.post(tick);
        return START_NOT_STICKY;
    }

    private void addWindows() {
        overlay = new OverlayView(this);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        p.alpha = 0.8f; // Android 12+ blocks touches through more opaque overlays
        if (Build.VERSION.SDK_INT >= 30) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        windows.addView(overlay, p);

        button = new TextView(this);
        button.setText("번");
        button.setTextSize(18);
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        button.setBackgroundColor(0xCC1565C0);
        int size = (int) (48 * getResources().getDisplayMetrics().density);
        buttonParams = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        buttonParams.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        button.setOnClickListener(v -> {
            enabled = !enabled;
            clear();
        });
        button.setOnLongClickListener(v -> {
            stopSelf();
            return true;
        });
        windows.addView(button, buttonParams);
    }

    private void setupCapture() {
        Point real = new Point();
        getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(real);
        width = real.x;
        height = real.y;
        int dpi = getResources().getDisplayMetrics().densityDpi;

        ImageReader old = reader;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(this::onFrame, main);
        if (display == null) {
            display = projection.createVirtualDisplay("manga", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, main);
        } else {
            display.resize(width, height, dpi);
            display.setSurface(reader.getSurface());
        }
        if (old != null) old.close();
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (projection == null) return;
        frame = null;
        current = null;
        clear();
        setupCapture();
    }

    private void onFrame(ImageReader source) {
        if (source != reader) return;
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
            Image.Plane plane = image.getPlanes()[0];
            int rowPixels = plane.getRowStride() / plane.getPixelStride();
            Bitmap full = Bitmap.createBitmap(rowPixels, image.getHeight(), Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(plane.getBuffer());
            frame = Bitmap.createBitmap(full, 0, 0, image.getWidth(), image.getHeight());
        }
        int[] next = grid(frame);
        if (current == null || differs(current, next)) changedAt = SystemClock.uptimeMillis();
        current = next;
        if (!checking && reference != null && differs(reference, current)) {
            checking = true;
            main.postDelayed(confirmChange, CONFIRM_MS);
        }
    }

    private int[] grid(Bitmap b) {
        int[] g = new int[COLS * ROWS];
        for (int y = 0; y < ROWS; y++) {
            for (int x = 0; x < COLS; x++) {
                int c = b.getPixel((2 * x + 1) * b.getWidth() / (2 * COLS), (2 * y + 1) * b.getHeight() / (2 * ROWS));
                g[y * COLS + x] = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3;
            }
        }
        return g;
    }

    private boolean differs(int[] a, int[] b) {
        int changed = 0, total = 0;
        // skip the status bar, the navigation bar and our own windows
        for (int i = COLS * 3; i < a.length - COLS * 3; i++) {
            if (mask[i]) continue;
            total++;
            if (Math.abs(a[i] - b[i]) > 40) changed++;
        }
        return total > 0 && changed * 100 > total * CHANGED_PERCENT;
    }

    private void hide(RectF r) {
        RectF wide = new RectF(r);
        wide.inset(-2f * width / COLS, -2f * height / ROWS); // margin around each box
        for (int y = 0; y < ROWS; y++) {
            for (int x = 0; x < COLS; x++) {
                if (wide.contains((x + 0.5f) * width / COLS, (y + 0.5f) * height / ROWS)) mask[y * COLS + x] = true;
            }
        }
    }

    private void hideButton() {
        int[] at = new int[2];
        button.getLocationOnScreen(at);
        hide(new RectF(at[0], at[1], at[0] + button.getWidth(), at[1] + button.getHeight()));
    }

    private void clear() {
        generation++; // any running request is now stale
        busy = false;
        reference = null;
        mask = new boolean[COLS * ROWS];
        hideButton();
        button.setText(enabled ? "번" : "꺼짐");
        overlay.show(new ArrayList<>(), width, height);
        changedAt = SystemClock.uptimeMillis();
    }

    private void maybeTranslate() {
        long now = SystemClock.uptimeMillis();
        if (!enabled || busy || reference != null || frame == null) return;
        if (now - changedAt < STABLE_MS || now - requestedAt < MIN_GAP_MS || now < blockedUntil) return;

        SharedPreferences prefs = getSharedPreferences("cfg", MODE_PRIVATE);
        String key = prefs.getString("key", "");
        String model = prefs.getString("model", "");
        Bitmap page = frame;
        int ticket = generation;
        mask = new boolean[COLS * ROWS];
        hideButton();
        reference = current;
        busy = true;
        requestedAt = now;
        button.setText("...");

        network.execute(() -> {
            List<Gemini.Bubble> bubbles = new ArrayList<>();
            try {
                Gemini.translate(page, key, model, bubble -> {
                    main.post(() -> {
                        if (ticket != generation) return; // page moved on
                        bubbles.add(bubble);
                        hide(overlay.rectOf(bubble, width, height));
                        overlay.show(new ArrayList<>(bubbles), width, height);
                    });
                    return ticket == generation;
                });
                main.post(() -> {
                    if (ticket != generation) return;
                    busy = false; // reference stays set, so this page is not asked again
                    button.setText("번");
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (ticket != generation) return;
                    busy = false;
                    if (bubbles.isEmpty()) reference = null; // try again later
                    button.setText("번");
                    blockedUntil = SystemClock.uptimeMillis() + 30000;
                    Toast.makeText(this, explain(e), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private static String explain(Exception e) {
        if (e instanceof Gemini.HttpError) {
            int code = ((Gemini.HttpError) e).code;
            if (code == 429) return "무료 사용 한도 초과. 잠시 후 다시 시도합니다 (429)";
            if (code == 404) return "모델 이름을 확인하세요 (404)";
            if (code == 400 || code == 403) return "API 키를 확인하세요 (" + code + ")";
            return "서버 오류 (" + code + ")";
        }
        return "번역 실패: " + e.getClass().getSimpleName();
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        network.shutdownNow();
        generation++;
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (overlay != null) windows.removeView(overlay);
        if (button != null) windows.removeView(button);
        super.onDestroy();
    }
}
