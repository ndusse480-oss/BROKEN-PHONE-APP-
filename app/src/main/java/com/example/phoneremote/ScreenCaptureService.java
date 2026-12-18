package com.example.phoneremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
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
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;

public class ScreenCaptureService extends Service {

    public static final String ACTION_STOP = "com.example.phoneremote.STOP_SCREEN";
    public static final int SCREEN_PORT = 8766;
    private static final String CHANNEL_ID = "screen_sharing";
    private static final int NOTIFICATION_ID = 1001;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private volatile byte[] latestFrame;
    private volatile long latestFrameVersion = 0;
    private long lastCaptureTime = 0;
    private int captureWidth;
    private int captureHeight;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra("data", Intent.class)
                : intent.getParcelableExtra("data");
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        createNotificationChannel();
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (!running) {
            running = true;
            startFrameServer();
        }
        restartProjection(resultCode, data);
        return START_NOT_STICKY;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Screen Sharing", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, ScreenCaptureService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this, 0, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle("Phone Remote")
                .setContentText("Sharing broken phone screen")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
                .setOngoing(true)
                .build();
    }

    private void restartProjection(int resultCode, Intent data) {
        releaseProjection();

        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            stopSelf();
            return;
        }

        mediaProjection = manager.getMediaProjection(resultCode, data);
        if (mediaProjection == null) {
            stopSelf();
            return;
        }

        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                releaseProjection();
            }
        }, new Handler(Looper.getMainLooper()));

        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null) {
            Display display = wm.getDefaultDisplay();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                display.getRealMetrics(metrics);
            } else {
                display.getMetrics(metrics);
            }
        } else {
            metrics = getResources().getDisplayMetrics();
        }

        captureWidth = 480;
        captureHeight = Math.max(2, captureWidth * metrics.heightPixels / Math.max(1, metrics.widthPixels));
        if (captureHeight % 2 != 0) captureHeight++;

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::captureLatestImage, new Handler(Looper.getMainLooper()));

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "PhoneRemoteScreen",
                captureWidth,
                captureHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                null);
    }

    private void captureLatestImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastCaptureTime < 140) return;
            lastCaptureTime = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();

            Bitmap rowBitmap = Bitmap.createBitmap(
                    rowStride / Math.max(1, pixelStride), captureHeight, Bitmap.Config.ARGB_8888);
            buffer.rewind();
            int copyBytes = Math.min(buffer.remaining(), rowBitmap.getByteCount());
            byte[] raw = new byte[copyBytes];
            buffer.get(raw);
            rowBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(raw));

            Bitmap cropped = Bitmap.createBitmap(rowBitmap, 0, 0, captureWidth, captureHeight);
            rowBitmap.recycle();

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG, 50, output);
            cropped.recycle();

            latestFrame = output.toByteArray();
            latestFrameVersion++;
        } catch (Exception ignored) {
        } finally {
            if (image != null) image.close();
        }
    }

    private void startFrameServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(SCREEN_PORT));
                while (running) {
                    Socket client = serverSocket.accept();
                    sendFramesToClient(client);
                }
            } catch (Exception ignored) {
            }
        }).start();
    }

    private void sendFramesToClient(Socket client) {
        new Thread(() -> {
            long sentVersion = 0;
            try {
                DataOutputStream output = new DataOutputStream(client.getOutputStream());
                while (running && !client.isClosed()) {
                    byte[] frame = latestFrame;
                    long version = latestFrameVersion;
                    if (frame != null && version != sentVersion) {
                        output.writeInt(frame.length);
                        output.write(frame);
                        output.flush();
                        sentVersion = version;
                    } else {
                        Thread.sleep(60);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { client.close(); } catch (Exception ignored) {}
            }
        }).start();
    }

    private void releaseProjection() {
        if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
        if (imageReader != null) { imageReader.close(); imageReader = null; }
        if (mediaProjection != null) { mediaProjection.stop(); mediaProjection = null; }
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        releaseProjection();
        super.onDestroy();
    }
}
