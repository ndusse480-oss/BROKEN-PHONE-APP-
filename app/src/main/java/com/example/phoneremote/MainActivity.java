package com.example.phoneremote;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int PORT = 8765;
    private static final int REQUEST_MEDIA_PROJECTION = 1001;

    private ScrollView mainScroll;
    private TextView statusText;
    private LinearLayout contentLayout;
    private ImageView screenView;
    private Bitmap lastBitmap;

    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private PrintWriter writer;
    private Socket clientSocket;
    private Socket screenSocket;
    private ServerSocket serverSocket;
    private boolean serverRunning = false;
    private volatile boolean screenReceiving = false;
    private float touchDownX;
    private float touchDownY;
    private long touchDownTime;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mainScroll = findViewById(R.id.mainScroll);
        statusText = findViewById(R.id.statusText);
        contentLayout = findViewById(R.id.contentLayout);

        Button receiverButton = findViewById(R.id.receiverButton);
        receiverButton.setOnClickListener(v -> showReceiver());

        Button controllerButton = findViewById(R.id.controllerButton);
        controllerButton.setOnClickListener(v -> showController());
    }

    private Button makeButton(String text, int colorHex) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setBackgroundColor(colorHex);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 8, 0, 8);
        button.setLayoutParams(params);
        return button;
    }

    private TextView makeText(String text, float size, int colorHex) {
        TextView textView = new TextView(this);
        textView.setText(text);
        textView.setTextSize(size);
        textView.setTextColor(colorHex);
        textView.setPadding(0, 6, 0, 6);
        return textView;
    }

    private void setStatus(String text) {
        runOnUiThread(() -> statusText.setText(text));
    }

    private void showReceiver() {
        contentLayout.removeAllViews();
        contentLayout.addView(makeText("Broken Phone Setup", 18, Color.parseColor("#0F172A")));
        contentLayout.addView(makeText(
                "1. Start Receiver\n2. Start Screen Sharing & allow\n3. Enable Phone Remote in Accessibility\n4. Enter the IP below on your working phone",
                14, Color.parseColor("#475569")));

        String accessState = RemoteAccessibilityService.instance != null ? "ON" : "OFF";
        contentLayout.addView(makeText("Accessibility: " + accessState, 15, Color.parseColor("#0F172A")));

        TextView ipText = makeText("IP: " + getLocalIpAddress(), 18, Color.parseColor("#1D4ED8"));
        contentLayout.addView(ipText);

        Button startButton = makeButton("Start Receiver", Color.parseColor("#1D4ED8"));
        startButton.setOnClickListener(v -> {
            ipText.setText("IP: " + getLocalIpAddress());
            startServer();
        });
        contentLayout.addView(startButton);

        Button screenButton = makeButton("Start Screen Sharing", Color.parseColor("#0F766E"));
        screenButton.setOnClickListener(v -> startScreenSharing());
        contentLayout.addView(screenButton);

        Button accessibilityButton = makeButton("Open Accessibility Settings", Color.parseColor("#334155"));
        accessibilityButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        contentLayout.addView(accessibilityButton);

        setStatus("Receiver mode ready.");
    }

    private void startScreenSharing() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2001);
        }
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            setStatus("Screen sharing is not available on this phone.");
            return;
        }
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
                serviceIntent.putExtra("resultCode", resultCode);
                serviceIntent.putExtra("data", data);
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(serviceIntent);
                } else {
                    startService(serviceIntent);
                }
                setStatus("Screen sharing started.");
            } else {
                setStatus("Screen sharing permission denied.");
            }
        }
    }

    private void showController() {
        contentLayout.removeAllViews();
        contentLayout.addView(makeText("Working Phone Controller", 18, Color.parseColor("#0F172A")));

        EditText ipInput = new EditText(this);
        ipInput.setHint("Broken phone IP (e.g. 192.168.1.25)");
        ipInput.setTextSize(16);
        ipInput.setSingleLine(true);
        contentLayout.addView(ipInput);

        Button connectButton = makeButton("Connect", Color.parseColor("#0F766E"));
        connectButton.setOnClickListener(v -> connectToReceiver(ipInput.getText().toString().trim()));
        contentLayout.addView(connectButton);

        screenView = new ImageView(this);
        screenView.setBackgroundColor(Color.parseColor("#1E293B"));
        screenView.setScaleType(ImageView.ScaleType.FIT_XY);
        LinearLayout.LayoutParams screenParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1050);
        screenParams.setMargins(0, 10, 0, 10);
        screenView.setLayoutParams(screenParams);
        screenView.setOnTouchListener((view, event) -> handleScreenTouch(event));
        contentLayout.addView(screenView);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        Button backButton = makeButton("Back", Color.parseColor("#334155"));
        backButton.setOnClickListener(v -> sendCommand("BACK"));
        Button homeButton = makeButton("Home", Color.parseColor("#334155"));
        homeButton.setOnClickListener(v -> sendCommand("HOME"));
        Button recentsButton = makeButton("Recent", Color.parseColor("#334155"));
        recentsButton.setOnClickListener(v -> sendCommand("RECENTS"));
        row1.addView(backButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row1.addView(homeButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row1.addView(recentsButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        contentLayout.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        Button swipeUpButton = makeButton("Swipe Up", Color.parseColor("#1D4ED8"));
        swipeUpButton.setOnClickListener(v -> sendCommand("SWIPE 0.5 0.8 0.5 0.25"));
        Button swipeDownButton = makeButton("Swipe Down", Color.parseColor("#1D4ED8"));
        swipeDownButton.setOnClickListener(v -> sendCommand("SWIPE 0.5 0.25 0.5 0.8"));
        row2.addView(swipeUpButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row2.addView(swipeDownButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        contentLayout.addView(row2);

        setStatus("Enter broken phone IP and tap Connect.");
    }

    private boolean handleScreenTouch(MotionEvent event) {
        if (screenView == null || screenView.getWidth() == 0 || screenView.getHeight() == 0) {
            return true;
        }
        float x = event.getX();
        float y = event.getY();
        int action = event.getActionMasked();

        if (action == MotionEvent.ACTION_DOWN) {
            if (mainScroll != null) mainScroll.requestDisallowInterceptTouchEvent(true);
            touchDownX = x;
            touchDownY = y;
            touchDownTime = System.currentTimeMillis();
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (mainScroll != null) mainScroll.requestDisallowInterceptTouchEvent(false);
            if (action == MotionEvent.ACTION_UP) {
                float startX = clamp(touchDownX / screenView.getWidth());
                float startY = clamp(touchDownY / screenView.getHeight());
                float endX = clamp(x / screenView.getWidth());
                float endY = clamp(y / screenView.getHeight());
                double distance = Math.hypot(x - touchDownX, y - touchDownY);
                long duration = System.currentTimeMillis() - touchDownTime;
                if (distance < 30 && duration > 550) {
                    sendCommand("LONG " + startX + " " + startY);
                } else if (distance < 30) {
                    sendCommand("TAP " + startX + " " + startY);
                } else {
                    sendCommand("SWIPE " + startX + " " + startY + " " + endX + " " + endY);
                }
            }
            return true;
        }
        return true;
    }

    private float clamp(float value) {
        if (value < 0f) return 0f;
        if (value > 1f) return 1f;
        return value;
    }

    private void startServer() {
        if (serverRunning) {
            setStatus("Receiver already running. IP: " + getLocalIpAddress());
            return;
        }
        serverRunning = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(PORT));
                setStatus("Receiver running. IP: " + getLocalIpAddress() + "\nWaiting for controller...");
                while (serverRunning) {
                    Socket socket = serverSocket.accept();
                    setStatus("Controller connected.");
                    handleClient(socket);
                }
            } catch (Exception e) {
                serverRunning = false;
                setStatus("Receiver error: " + e.getMessage());
            }
        }).start();
    }

    private void handleClient(Socket socket) {
        new Thread(() -> {
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                String line;
                while ((line = reader.readLine()) != null) {
                    handleCommand(line.trim());
                }
                setStatus("Controller disconnected.");
            } catch (Exception e) {
                setStatus("Connection closed: " + e.getMessage());
            }
        }).start();
    }

    private void handleCommand(String command) {
        RemoteAccessibilityService service = RemoteAccessibilityService.instance;
        if (service == null) {
            setStatus("Accessibility is OFF. Enable Phone Remote in Accessibility Settings.");
            return;
        }
        try {
            String[] parts = command.split(" ");
            if (parts.length == 0) return;
            switch (parts[0]) {
                case "TAP":
                    service.tap(Float.parseFloat(parts[1]), Float.parseFloat(parts[2]));
                    break;
                case "LONG":
                    service.longPress(Float.parseFloat(parts[1]), Float.parseFloat(parts[2]));
                    break;
                case "SWIPE":
                    service.swipe(
                            Float.parseFloat(parts[1]),
                            Float.parseFloat(parts[2]),
                            Float.parseFloat(parts[3]),
                            Float.parseFloat(parts[4]));
                    break;
                case "BACK":
                    service.back();
                    break;
                case "HOME":
                    service.home();
                    break;
                case "RECENTS":
                    service.recents();
                    break;
            }
            setStatus("Last: " + command + " | Gesture: " + RemoteAccessibilityService.lastGestureStatus);
        } catch (Exception e) {
            setStatus("Bad command: " + command);
        }
    }

    private void connectToReceiver(String ip) {
        if (ip.isEmpty()) {
            setStatus("Enter the broken phone IP address first.");
            return;
        }
        screenReceiving = false;
        try { if (screenSocket != null) screenSocket.close(); } catch (Exception ignored) {}
        setStatus("Connecting to " + ip + "...");
        startScreenReceiver(ip);
        networkExecutor.execute(() -> {
            try {
                if (clientSocket != null) clientSocket.close();
                clientSocket = new Socket(ip, PORT);
                writer = new PrintWriter(clientSocket.getOutputStream(), true);
                setStatus("Connected. Waiting for live screen frames...");
            } catch (Exception e) {
                writer = null;
                setStatus("Connect failed: " + e.getMessage());
            }
        });
    }

    private void startScreenReceiver(String ip) {
        screenReceiving = true;
        new Thread(() -> {
            Socket socket = null;
            for (int attempt = 0; attempt < 25 && socket == null && screenReceiving; attempt++) {
                try {
                    socket = new Socket();
                    socket.connect(new InetSocketAddress(ip, ScreenCaptureService.SCREEN_PORT), 3000);
                } catch (Exception e) {
                    socket = null;
                    setStatus("Waiting for Screen Sharing on broken phone...");
                    try { Thread.sleep(1800); } catch (InterruptedException ignored) {}
                }
            }
            if (socket == null) {
                screenReceiving = false;
                setStatus("No screen stream. Start Screen Sharing on broken phone, then Connect.");
                return;
            }
            screenSocket = socket;
            try {
                DataInputStream input = new DataInputStream(socket.getInputStream());
                setStatus("Screen connected. Tap or swipe directly on the preview.");
                while (screenReceiving) {
                    int length = input.readInt();
                    if (length <= 0 || length > 5000000) break;
                    byte[] frame = new byte[length];
                    input.readFully(frame);
                    Bitmap bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.length);
                    if (bitmap != null && screenView != null) {
                        runOnUiThread(() -> {
                            Bitmap old = lastBitmap;
                            lastBitmap = bitmap;
                            screenView.setImageBitmap(bitmap);
                            if (old != null && !old.isRecycled()) old.recycle();
                        });
                    }
                }
            } catch (Exception e) {
                setStatus("Screen disconnected: " + e.getMessage());
            } finally {
                screenReceiving = false;
                try { socket.close(); } catch (Exception ignored) {}
            }
        }).start();
    }

    private void sendCommand(String command) {
        networkExecutor.execute(() -> {
            if (writer == null) {
                setStatus("Not connected yet.");
                return;
            }
            writer.println(command);
            setStatus("Sent: " + command);
        });
    }

    private String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "Not found (connect Wi-Fi/hotspot)";
    }
}
