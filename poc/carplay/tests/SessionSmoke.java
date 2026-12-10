package app.gearslip.carplay;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Host harness for the exact session and packet classes packaged in the APK. */
public final class SessionSmoke {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        Path fixture = Paths.get(args[1]);
        int count = Integer.parseInt(args[2]);
        AtomicInteger touches = new AtomicInteger();
        AtomicInteger keyFrames = new AtomicInteger();
        CarPlaySession.Listener listener = new CarPlaySession.Listener() {
            @Override public void onStatus(String message) { System.err.println("SESSION " + message); }
            @Override public void onTouch(int action, float x, float y) {
                if (x < 0 || x > 1 || y < 0 || y > 1) throw new AssertionError("Touch outside normalized range");
                touches.incrementAndGet();
                System.out.println("TOUCH " + action + " " + x + " " + y);
            }
            @Override public void onKeyFrameRequested() { keyFrames.incrementAndGet(); }
        };
        List<byte[]> frames = new ArrayList<>();
        try (Stream<Path> paths = Files.list(fixture)) {
            for (Path path : (Iterable<Path>) paths.filter(p -> p.getFileName().toString().startsWith("frame-"))
                    .sorted(Comparator.naturalOrder())::iterator) frames.add(Files.readAllBytes(path));
        }
        try (CarPlaySession sender = new CarPlaySession("127.0.0.1", port, listener)) {
            CarPlaySession.VideoSpec spec = sender.connect();
            if (spec.width != 800 || spec.height != 480) throw new AssertionError("Display negotiation failed");
            sender.sendConfig(Files.readAllBytes(fixture.resolve("config.h264")));
            for (int n = 0; n < count; n++) {
                sender.sendFrame(frames.get(n % frames.size()), n * 100_000L);
                Thread.sleep(100);
            }
        }
        System.out.println("RESULT frames=" + count + " touches=" + touches.get() + " keyframes=" + keyFrames.get());
    }
}
