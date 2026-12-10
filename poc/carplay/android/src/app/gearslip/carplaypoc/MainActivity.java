package app.gearslip.carplaypoc;

import app.gearslip.carplay.*;

import android.app.Activity;
import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Standalone wireless test-card sender for an explicitly selected CarPlay receiver.
 * The app owns rendering, encoding and the network session. No vendor SDK runs.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "CarPlayPoC";
    private final CardState state = new CardState();
    private volatile Session session;
    private CardView view;
    private EditText phoneAddressInput;
    private Spinner stereoInput;
    private final List<String> stereoAddresses = new ArrayList<>();
    private volatile WirelessCarPlay wireless;
    private volatile int generation;
    private SharedPreferences preferences;
    private final ArrayDeque<String> diagnostics = new ArrayDeque<>();
    private final ExecutorService bootstrapQueue = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "carplay-poc-bootstrap"); t.setDaemon(true); return t;
    });

    private void report(String message) {
        state.status = message;
        synchronized (diagnostics) {
            if (diagnostics.size() >= 150) diagnostics.removeFirst();
            diagnostics.addLast(SystemClock.elapsedRealtime() / 1000 + "s " + message);
        }
        Log.i(TAG, message);
    }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        preferences = getSharedPreferences("carplay-poc", MODE_PRIVATE);
        report("Pair the stereo in Android Settings, then choose it here");
        view = new CardView();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(13, 25, 37));
        LinearLayout controls = new LinearLayout(this);
        stereoInput = new Spinner(this);
        Button pair = new Button(this);
        pair.setText("Bluetooth settings");
        pair.setOnClickListener(button -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        Button refresh = new Button(this);
        refresh.setText("Refresh stereos");
        refresh.setOnClickListener(button -> loadStereos());
        Button connect = new Button(this);
        connect.setText("Connect");
        connect.setOnClickListener(button -> connectWireless());
        Button stop = new Button(this);
        stop.setText("Stop");
        stop.setOnClickListener(button -> { stopSession(); report("Stopped"); });
        controls.addView(stereoInput, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(pair);
        controls.addView(refresh);
        controls.addView(connect);
        controls.addView(stop);
        root.addView(controls);
        LinearLayout identity = new LinearLayout(this);
        TextView explanation = new TextView(this);
        explanation.setText("This phone's Bluetooth address (Android Settings → About phone → Status):");
        explanation.setTextColor(Color.LTGRAY);
        phoneAddressInput = new EditText(this);
        phoneAddressInput.setTextColor(Color.WHITE);
        phoneAddressInput.setHintTextColor(Color.LTGRAY);
        phoneAddressInput.setHint("AA:BB:CC:DD:EE:FF");
        phoneAddressInput.setSingleLine(true);
        phoneAddressInput.setText(preferences.getString("phone-address", ""));
        phoneAddressInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        identity.addView(explanation, new LinearLayout.LayoutParams(0, -2, 1));
        identity.addView(phoneAddressInput, new LinearLayout.LayoutParams(280, -2));
        root.addView(identity);
        Button copy = new Button(this);
        copy.setText("Copy connection log");
        copy.setOnClickListener(button -> {
            StringBuilder log = new StringBuilder("CarPlay PoC 0.2-wireless\nAndroid API ").append(Build.VERSION.SDK_INT).append('\n');
            synchronized (diagnostics) { for (String entry : diagnostics) log.append(entry).append('\n'); }
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("CarPlay PoC connection log", log.toString()));
            android.widget.Toast.makeText(this, "Connection log copied", android.widget.Toast.LENGTH_SHORT).show();
        });
        root.addView(copy);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        Log.i(TAG, "Local preview ready; no automatic connection");
        if (bluetoothPermission()) loadStereos();
    }

    private boolean bluetoothPermission() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private void loadStereos() {
        if (!bluetoothPermission()) {
            requestPermissions(new String[] { Manifest.permission.BLUETOOTH_CONNECT }, 10);
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { report("Turn Bluetooth on in Android Settings"); return; }
        stereoAddresses.clear();
        List<String> names = new ArrayList<>();
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            stereoAddresses.add(device.getAddress());
            names.add((device.getName() == null ? "Paired device" : device.getName()) + " · " + device.getAddress());
        }
        if (names.isEmpty()) names.add("No paired stereos — open Bluetooth settings");
        ArrayAdapter<String> list = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        list.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        stereoInput.setAdapter(list);
        String saved = preferences.getString("stereo", "");
        int index = stereoAddresses.indexOf(saved);
        if (index >= 0) stereoInput.setSelection(index);
    }

    private void connectWireless() {
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            for (String permission : new String[] { Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN })
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (!missing.isEmpty()) {
            report("Nearby-device and location permissions allow Bluetooth and stereo Wi-Fi setup");
            requestPermissions(missing.toArray(new String[0]), 11);
            return;
        }
        int selected = stereoInput.getSelectedItemPosition();
        if (selected < 0 || selected >= stereoAddresses.size()) { report("Pair the stereo and tap Refresh stereos"); return; }
        String target = stereoAddresses.get(selected);
        String address = phoneAddressInput.getText().toString().trim().toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(address) || address.equals("02:00:00:00:00:00")) {
            report("Enter this phone's actual Bluetooth address from Android Settings");
            return;
        }
        stopSession();
        final int round = generation;
        preferences.edit().putString("phone-address", address).putString("stereo", target).apply();
        WirelessCarPlay next = new WirelessCarPlay(this, target, address, new WirelessCarPlay.Listener() {
            @Override public void onStatus(String message) { if (generation == round) report(message); }
            @Override public void onNetworkLost() {
                runOnUiThread(() -> {
                    if (generation != round) return;
                    Session old = session;
                    session = null;
                    if (old != null) old.stop();
                    report("Stereo Wi-Fi lost; retaining its request for recovery");
                });
            }
            @Override public void onReady(WirelessCarPlay.Receiver receiver) {
                runOnUiThread(() -> {
                    if (generation != round) return;
                    try {
                        CarPlayPairing.Identity identity = loadIdentity(target);
                        CarPlaySession.Options options = new CarPlaySession.Options(receiver.legacy ? CarPlaySession.Profile.LEGACY_NO_PAIRING
                                : CarPlaySession.Profile.HAP, identity, receiver.publicKey, address);
                        Session media = new Session(receiver.host, receiver.port, options, target);
                        session = media;
                        media.worker.start();
                    } catch (IOException | RuntimeException error) { stopSession(); report("Pairing setup failed: " + error.getMessage()); }
                });
            }
            @Override public void onError(String message) {
                runOnUiThread(() -> { if (generation == round) { stopSession(); report(message); } });
            }
        });
        wireless = next;
        bootstrapQueue.execute(() -> {
            if (generation != round) { next.close(); return; }
            try { next.start(); }
            catch (IOException | RuntimeException error) {
                next.close();
                if (generation == round) report("Wireless connection failed: " + error.getMessage());
            }
        });
    }

    private CarPlayPairing.Identity loadIdentity(String target) throws IOException {
        String id = preferences.getString("identity.id", null), seed = preferences.getString("identity.seed", null);
        if (id == null || seed == null) {
            CarPlayPairing.Identity created = CarPlayPairing.Identity.generate();
            preferences.edit().putString("identity.id", created.identifier())
                    .putString("identity.seed", Base64.encodeToString(created.seed(), Base64.NO_WRAP)).apply();
            return created;
        }
        String key = preferences.getString(target + ".receiver-key", null);
        try {
            return new CarPlayPairing.Identity(id, Base64.decode(seed, Base64.NO_WRAP),
                    preferences.getString(target + ".receiver-id", null), key == null ? null : Base64.decode(key, Base64.NO_WRAP));
        } catch (IllegalArgumentException invalid) { throw new IOException("Saved pairing identity is invalid", invalid); }
    }

    private void saveIdentity(String target, CarPlayPairing.Identity identity) {
        if (identity == null || identity.receiverKey() == null) return;
        preferences.edit().putString(target + ".receiver-id", identity.receiverIdentifier())
                .putString(target + ".receiver-key", Base64.encodeToString(identity.receiverKey(), Base64.NO_WRAP)).apply();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == 10 || code == 11) {
            if (bluetoothPermission()) {
                loadStereos();
                report("Permissions updated; choose the stereo and tap Connect");
            } else report("Bluetooth permission declined; allow Nearby devices in Android app settings to connect");
        }
    }

    private void stopSession() {
        generation++;
        Session previous = session;
        session = null;
        if (previous != null) previous.stop();
        WirelessCarPlay setup = wireless;
        wireless = null;
        if (setup != null) {
            bootstrapQueue.execute(setup::close);
        }
    }

    @Override public void onResume() {
        super.onResume();
        view.active = true;
        view.invalidate();
    }

    @Override public void onPause() {
        // System Bluetooth/location/Wi-Fi consent can pause this activity.
        // Keep the selected connection alive while those dialogs are displayed.
        if (view != null) view.active = false;
        super.onPause();
    }

    @Override public void onDestroy() {
        stopSession();
        bootstrapQueue.shutdown();
        super.onDestroy();
    }

    private final class Session implements Runnable {
        final Thread worker = new Thread(this, "carplay-poc-encoder");
        volatile boolean stopped;
        volatile boolean keyFrameRequested;
        volatile CarPlaySession connection;
        final String host;
        final int port;
        final CarPlaySession.Options options;
        final String target;

        Session(String host, int port, CarPlaySession.Options options, String target) {
            this.host = host; this.port = port; this.options = options; this.target = target;
        }

        void stop() {
            stopped = true;
            worker.interrupt();
            CarPlaySession current = connection;
            if (current != null) {
                Thread closer = new Thread(() -> {
                    try { current.close(); } catch (IOException error) { Log.d(TAG, "Closing session", error); }
                }, "carplay-poc-close");
                closer.setDaemon(true);
                closer.start();
            }
        }

        void status(String message) {
            if (!stopped && session == this) {
                if (message.startsWith("CarPlay session; frames sent ")) state.status = message;
                else report(message);
            }
        }

        @Override public void run() {
            CarPlaySession.Listener listener = new CarPlaySession.Listener() {
                @Override public void onStatus(String message) { status(message); }
                @Override public void onTouch(int action, float x, float y) {
                    if (!stopped && session == Session.this)
                        state.touch(x * state.width, y * state.height, action == 0);
                }
                @Override public void onKeyFrameRequested() { keyFrameRequested = true; }
            };
            try (CarPlaySession receiver = new CarPlaySession(host, port, listener, options)) {
                    connection = receiver;
                    if (stopped) return;
                    status("Connecting to receiver");
                    CarPlaySession.VideoSpec spec = receiver.connect();
                    state.width = spec.width;
                    state.height = spec.height;
                    status("Session accepted; preparing encoder");
                    encode(receiver, spec.width, spec.height, Math.min(spec.fps, 10));
                } catch (Exception error) {
                    if (!stopped) {
                        Log.w(TAG, "Streaming attempt ended", error);
                        status("Connection ended: " + error.getMessage());
                    }
                } finally {
                    saveIdentity(target, options.identity);
                    connection = null;
                    runOnUiThread(() -> { if (session == Session.this) stopSession(); });
                }
            Log.i(TAG, "Encoder worker stopped");
        }

        void encode(CarPlaySession receiver, int width, int height, int fps) throws IOException {
            MediaCodec codec = null;
            Bitmap bitmap = null;
            boolean codecStarted = false;
            try {
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                format.setInteger(MediaFormat.KEY_BIT_RATE, Math.min(6_000_000, Math.max(1_000_000, width * height * fps / 4)));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                codec = MediaCodec.createEncoderByType("video/avc");
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                codecStarted = true;
                Bundle request = new Bundle();
                request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(request);

                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                int[] argb = new int[width * height];
                H264AnnexB nal = new H264AnnexB();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                byte[] sentConfiguration = null;
                long framesSent = 0, framesDrawn = 0;
                boolean haveIdr = false;
                long began = System.nanoTime(), nextFrame = began;
                long period = 1_000_000_000L / fps;
                Log.i(TAG, "Encoder started: " + codec.getName() + "; " + width + "x" + height + " @ " + fps);
                while (!stopped && !Thread.currentThread().isInterrupted()) {
                    if (keyFrameRequested) {
                        keyFrameRequested = false;
                        codec.setParameters(request);
                    }
                    long now = System.nanoTime();
                    if (now >= nextFrame) {
                        int inputIndex = codec.dequeueInputBuffer(10_000);
                        if (inputIndex >= 0) {
                            drawCard(canvas, paint, width, height, state.snapshot(), true, framesDrawn++);
                            bitmap.getPixels(argb, 0, width, 0, 0, width, height);
                            Image image = codec.getInputImage(inputIndex);
                            if (image == null) throw new IOException("Encoder has no writable YUV input Image");
                            try {
                                Rect crop = image.getCropRect();
                                if (crop.left != 0 || crop.top != 0 || crop.width() != width || crop.height() != height) {
                                    throw new IOException("Unexpected encoder Image crop");
                                }
                                Image.Plane[] planes = image.getPlanes();
                                if (planes.length != 3) throw new IOException("Encoder requires three YUV planes");
                                Yuv420.writeArgb(argb, width, height,
                                        planes[0].getBuffer(), planes[0].getRowStride(), planes[0].getPixelStride(),
                                        planes[1].getBuffer(), planes[1].getRowStride(), planes[1].getPixelStride(),
                                        planes[2].getBuffer(), planes[2].getRowStride(), planes[2].getPixelStride());
                                codec.queueInputBuffer(inputIndex, 0, width * height * 3 / 2, (now - began) / 1000, 0);
                            } finally {
                                image.close();
                            }
                            // Drop missed ticks when conversion takes longer than a frame period.
                            nextFrame = Math.max(nextFrame + period, System.nanoTime());
                        }
                    }

                    int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                    while (outputIndex != MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            MediaFormat output = codec.getOutputFormat();
                            for (String key : new String[] {"csd-0", "csd-1"}) {
                                ByteBuffer config = output.getByteBuffer(key);
                                if (config != null) nal.absorbConfig(copy(config, config.position(), config.remaining()));
                            }
                        } else if (outputIndex >= 0) {
                            try {
                                if (info.size > 0) {
                                    ByteBuffer output = codec.getOutputBuffer(outputIndex);
                                    if (output == null) throw new IOException("Missing encoder output buffer");
                                    byte[] packet = copy(output, info.offset, info.size);
                                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                        nal.absorbConfig(packet);
                                    } else {
                                        byte[] frame = nal.accessUnit(packet);
                                        byte[] config = nal.configuration();
                                        if (config != null) {
                                            if (sentConfiguration == null) {
                                                receiver.sendConfig(config);
                                                sentConfiguration = config;
                                                Log.i(TAG, "SPS/PPS sent: " + config.length + " bytes");
                                            } else if (!Arrays.equals(config, sentConfiguration)) {
                                                // Keep this PoC's video format fixed for the session.
                                                throw new IOException("SPS/PPS changed; restart the CarPlay session");
                                            }
                                            boolean idr = H264AnnexB.containsType(frame, 5);
                                            if (haveIdr || idr) {
                                                receiver.sendFrame(frame, info.presentationTimeUs);
                                                haveIdr = true;
                                                framesSent++;
                                                status("CarPlay session; frames sent " + framesSent);
                                                if (framesSent == 1 || framesSent % 100 == 0) {
                                                    Log.i(TAG, "Frames sent=" + framesSent + "; CarPlay output unverified");
                                                }
                                            }
                                        } else {
                                            status("Session accepted; waiting for SPS/PPS");
                                        }
                                    }
                                }
                                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    throw new IOException("Encoder ended its stream");
                                }
                            } finally {
                                codec.releaseOutputBuffer(outputIndex, false);
                            }
                        }
                        if (stopped) break;
                        outputIndex = codec.dequeueOutputBuffer(info, 0);
                    }
                }
            } finally {
                if (codec != null) {
                    try { if (codecStarted) codec.stop(); }
                    catch (RuntimeException error) { Log.w(TAG, "Stopping encoder", error); }
                    finally { codec.release(); }
                }
                if (bitmap != null) bitmap.recycle();
            }
        }
    }

    private static byte[] copy(ByteBuffer input, int offset, int size) throws IOException {
        if (size < 0 || size > H264AnnexB.MAX_PACKET || offset < 0 || offset > input.limit() - size) {
            throw new IOException("Invalid encoder output range");
        }
        ByteBuffer view = input.duplicate();
        view.position(offset);
        view.limit(offset + size);
        byte[] data = new byte[size];
        view.get(data);
        return data;
    }

    private static final class Snapshot {
        final long taps;
        final float x, y;
        final String status;
        Snapshot(long taps, float x, float y, String status) {
            this.taps = taps; this.x = x; this.y = y; this.status = status;
        }
    }

    private static final class CardState {
        volatile int width = 800, height = 480;
        volatile String status = "Starting";
        private long taps;
        private float x = -1, y = -1;
        synchronized void touch(float x, float y, boolean down) {
            if (down) taps++;
            this.x = x; this.y = y;
        }
        synchronized Snapshot snapshot() { return new Snapshot(taps, x, y, status); }
    }

    private final class CardView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        volatile boolean active;
        private float scale = 1, offsetX, offsetY;
        private long frame;
        CardView() { super(MainActivity.this); setFocusable(true); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int width = state.width, height = state.height;
            scale = Math.min(getWidth() / (float) width, getHeight() / (float) height);
            offsetX = (getWidth() - width * scale) / 2;
            offsetY = (getHeight() - height * scale) / 2;
            canvas.drawColor(Color.BLACK);
            canvas.save();
            canvas.translate(offsetX, offsetY);
            canvas.scale(scale, scale);
            drawCard(canvas, paint, width, height, state.snapshot(), false, frame++);
            canvas.restore();
            if (active) postInvalidateDelayed(100);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (scale <= 0) return true;
            float x = (event.getX() - offsetX) / scale, y = (event.getY() - offsetY) / scale;
            if (x >= 0 && y >= 0 && x < state.width && y < state.height) {
                state.touch(x, y, event.getActionMasked() == MotionEvent.ACTION_DOWN);
                invalidate();
                if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
            }
            return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }

    private static void drawCard(Canvas canvas, Paint paint, int width, int height,
            Snapshot state, boolean encoded, long frame) {
        // Design coordinates keep labels readable at every negotiated size.
        canvas.save();
        canvas.scale(width / 800f, height / 480f);
        canvas.drawColor(encoded ? Color.rgb(13, 58, 34) : Color.rgb(13, 25, 55));
        paint.setStyle(Paint.Style.FILL);
        int[] colors = {0xffee5555, 0xff55cc88, 0xff6699ee, 0xffeebb44};
        for (int n = 0; n < 4; n++) {
            paint.setColor(colors[n]);
            canvas.drawRect(n * 200, 0, (n + 1) * 200, 12, paint);
            canvas.drawRect(n * 200, 468, (n + 1) * 200, 480, paint);
        }
        paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        paint.setTextSize(48);
        paint.setColor(Color.WHITE);
        canvas.drawText("Hello CarPlay", 32, 83, paint);
        paint.setTypeface(android.graphics.Typeface.MONOSPACE);
        paint.setTextSize(19);
        paint.setColor(0xff8ebdeb);
        String marker = encoded ? "ENCODED VIDEO / CARPLAY NETWORK SESSION"
                : "LOCAL PREVIEW / ENCODER OUTPUT IS GREEN";
        canvas.drawText(marker, 34, 121, paint);
        paint.setColor(Color.WHITE);
        paint.setTextSize(25);
        canvas.drawText("Tap count: " + state.taps, 34, 192, paint);
        String point = state.x < 0 ? "Touch: waiting" : "Touch: " + Math.round(state.x) + ", " + Math.round(state.y);
        canvas.drawText(point, 34, 234, paint);
        paint.setTextSize(20);
        canvas.drawText("Frame " + frame + "  |  " + width + " x " + height, 34, 278, paint);
        paint.setTextSize(16);
        canvas.drawText(state.status, 34, 356, paint);
        paint.setColor(0xffaab4c1);
        canvas.drawText("CarPlay output must be verified on the head unit", 34, 385, paint);
        paint.setColor(0xff55cc88);
        float phase = (SystemClock.uptimeMillis() % 4000) / 4000f;
        canvas.drawCircle(40 + phase * 720, 430, 13, paint);
        if (state.x >= 0) {
            float x = state.x * 800 / width, y = state.y * 480 / height;
            paint.setColor(0xffeebb44);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3);
            canvas.drawCircle(x, y, 22, paint);
            canvas.drawLine(x - 30, y, x + 30, y, paint);
            canvas.drawLine(x, y - 30, x, y + 30, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        canvas.restore();
    }
}
