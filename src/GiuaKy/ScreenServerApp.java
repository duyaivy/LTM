package GiuaKy;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.imageio.*;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.util.zip.Deflater;

class ScreenServer {
    private final AtomicReference<Frame> latest = new AtomicReference<>();
    private final ScheduledExecutorService capExec = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService clientExec = Executors.newCachedThreadPool();
    private final AtomicInteger clientCount = new AtomicInteger(0);
    private final CopyOnWriteArrayList<ScreenClientHandler> clients = new CopyOnWriteArrayList<>();
    private static final int MAX_CLIENTS = 50;

    void start() throws Exception {
        CaptureTask captureTask = new CaptureTask(latest, clients);
        capExec.scheduleAtFixedRate(captureTask, 0, 33, TimeUnit.MILLISECONDS);

        try (ServerSocket server = new ServerSocket(2345)) {
            System.out.println("Server started on port 2345 - Delta encoding enabled");
            while (true) {
                Socket s = server.accept();
                if (clientCount.get() >= MAX_CLIENTS) {
                    System.out.println("Max clients reached, rejecting connection");
                    s.close();
                    continue;
                }

                s.setTcpNoDelay(true);
                s.setSendBufferSize(1 << 20);
                s.setKeepAlive(true);

                ScreenClientHandler handler = new ScreenClientHandler(s, latest, clientCount, clients);
                clients.add(handler);
                clientExec.execute(handler);
                System.out.println("Client connected. Total: " + clientCount.incrementAndGet());
            }
        } finally {
            shutdown();
        }
    }

    void shutdown() {
        System.out.println("Shutting down server...");
        capExec.shutdownNow();
        clientExec.shutdownNow();
        clients.forEach(ScreenClientHandler::close);
    }

    // Frame type: 0=Full, 1=Delta
    static record Frame(byte[] data, int seq, int width, int height, long timestamp,
            byte type, int[] rawPixels) {
    }
}

class CaptureTask implements Runnable {
    private final AtomicReference<ScreenServer.Frame> latest;
    private final CopyOnWriteArrayList<ScreenClientHandler> clients;
    private final Robot robot;
    private final Rectangle capRect;
    private final BufferedImage workRgb;
    private final Graphics2D g2;
    private final ByteArrayOutputStream bos = new ByteArrayOutputStream(2_000_000);
    private final ImageWriter jpgWriter;
    private final ImageWriteParam param;
    private int seq = 0;
    private double scale = 0.6; // Giảm xuống 60% để tăng tốc
    private float quality = 0.45f;

    // HƯỚNG 3: Delta encoding
    private int[] prevPixels = null;
    private int fullFrameInterval = 10; // Gửi full frame mỗi 10 frames
    private int framesSinceLastFull = 0;

    // HƯỚNG 1: Tối ưu capture time
    private final int TARGET_CAPTURE_MS = 15; // Mục tiêu < 15ms
    private long lastAdjustTime = System.currentTimeMillis();

    CaptureTask(AtomicReference<ScreenServer.Frame> latest,
            CopyOnWriteArrayList<ScreenClientHandler> clients) throws Exception {
        this.latest = latest;
        this.clients = clients;
        this.robot = new Robot();
        this.capRect = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());

        int w = (int) (capRect.width * scale);
        int h = (int) (capRect.height * scale);
        workRgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        g2 = workRgb.createGraphics();
        // HƯỚNG 1: Dùng NEAREST_NEIGHBOR thay vì BILINEAR (nhanh hơn 2-3x)
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING,
                RenderingHints.VALUE_RENDER_SPEED);

        jpgWriter = ImageIO.getImageWritersByFormatName("jpg").next();
        param = jpgWriter.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);
    }

    @Override
    public void run() {
        try {
            long t0 = System.nanoTime();

            // HƯỚNG 1: Capture tối ưu
            BufferedImage src = robot.createScreenCapture(capRect);
            long captureMs = (System.nanoTime() - t0) / 1_000_000;

            // Scale nhanh với NEAREST_NEIGHBOR
            g2.drawImage(src, 0, 0, workRgb.getWidth(), workRgb.getHeight(), null);

            // Lấy raw pixels cho delta encoding
            int[] currPixels = ((DataBufferInt) workRgb.getRaster().getDataBuffer()).getData();

            byte frameType;
            byte[] frameBytes;

            // HƯỚNG 3: Delta encoding - chỉ gửi pixels thay đổi
            if (prevPixels != null && framesSinceLastFull < fullFrameInterval) {
                frameBytes = encodeDeltaFrame(prevPixels, currPixels);
                frameType = 1; // Delta frame
                framesSinceLastFull++;
            } else {
                // Full frame
                bos.reset();
                try (var ios = new MemoryCacheImageOutputStream(bos)) {
                    jpgWriter.setOutput(ios);
                    jpgWriter.write(null, new IIOImage(workRgb, null, null), param);
                    ios.flush();
                }
                frameBytes = bos.toByteArray();
                frameType = 0; // Full frame
                framesSinceLastFull = 0;
            }

            // Lưu pixels cho lần sau
            prevPixels = currPixels.clone();

            long timestamp = System.currentTimeMillis();
            latest.set(new ScreenServer.Frame(frameBytes, ++seq, workRgb.getWidth(),
                    workRgb.getHeight(), timestamp, frameType, currPixels));

            clients.forEach(ScreenClientHandler::notifyNewFrame);

            long dtMs = (System.nanoTime() - t0) / 1_000_000;

            // HƯỚNG 1 & 2: Adaptive tuning
            if (timestamp - lastAdjustTime > 3000) {
                adaptiveTuning(dtMs, captureMs, frameBytes.length);
                lastAdjustTime = timestamp;
            }

            if (seq % 30 == 0) {
                String type = frameType == 0 ? "FULL" : "DELTA";
                System.out.printf("Frame %d [%s]: %d bytes (%.1f%% of full), %dms (cap:%dms), q:%.2f, scale:%.2f%n",
                        seq, type, frameBytes.length,
                        frameType == 1 ? (100.0 * frameBytes.length / bos.size()) : 100.0,
                        dtMs, captureMs, quality, scale);
            }
        } catch (Exception e) {
            System.err.println("Capture error: " + e.getMessage());
        }
    }

    // HƯỚNG 3: Encode delta frame - chỉ gửi pixels thay đổi
    private byte[] encodeDeltaFrame(int[] prev, int[] curr) throws IOException {
        ByteArrayOutputStream deltaStream = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(deltaStream);

        int changeCount = 0;
        // Đếm số pixels thay đổi
        for (int i = 0; i < curr.length; i++) {
            if (prev[i] != curr[i])
                changeCount++;
        }

        // Nếu thay đổi > 30%, gửi full frame thì lợi hơn
        if (changeCount > curr.length * 0.3) {
            framesSinceLastFull = fullFrameInterval; // Force full frame next time
            bos.reset();
            try (var ios = new MemoryCacheImageOutputStream(bos)) {
                jpgWriter.setOutput(ios);
                jpgWriter.write(null, new IIOImage(workRgb, null, null), param);
                ios.flush();
            }
            return bos.toByteArray();
        }

        dos.writeInt(changeCount); // Số pixels thay đổi

        // Gửi index + color của pixels thay đổi
        for (int i = 0; i < curr.length; i++) {
            if (prev[i] != curr[i]) {
                dos.writeInt(i); // Vị trí pixel
                dos.writeInt(curr[i]); // Màu mới
            }
        }

        dos.flush();

        // HƯỚNG 2: Nén delta data bằng Deflater
        byte[] rawDelta = deltaStream.toByteArray();
        ByteArrayOutputStream compressedStream = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        deflater.setInput(rawDelta);
        deflater.finish();

        byte[] buffer = new byte[1024];
        while (!deflater.finished()) {
            int count = deflater.deflate(buffer);
            compressedStream.write(buffer, 0, count);
        }
        deflater.end();

        return compressedStream.toByteArray();
    }

    // HƯỚNG 1 & 2: Adaptive tuning theo hiệu năng
    private void adaptiveTuning(long totalMs, long captureMs, int dataSize) {
        // Nếu capture quá chậm → giảm resolution
        if (captureMs > TARGET_CAPTURE_MS && scale > 0.4) {
            scale -= 0.05;
            int w = (int) (capRect.width * scale);
            int h = (int) (capRect.height * scale);
            workRgb.flush();
            System.out.println("Reduced scale to " + scale);
        } else if (captureMs < TARGET_CAPTURE_MS * 0.7 && scale < 0.8) {
            scale += 0.05;
            System.out.println("Increased scale to " + scale);
        }

        // Nếu encode quá chậm → giảm quality
        if (totalMs > 30 && quality > 0.3f) {
            quality -= 0.05f;
            param.setCompressionQuality(quality);
            System.out.println("Reduced quality to " + quality);
        } else if (totalMs < 20 && quality < 0.7f && dataSize < 100_000) {
            quality += 0.05f;
            param.setCompressionQuality(quality);
            System.out.println("Increased quality to " + quality);
        }
    }
}

class ScreenClientHandler implements Runnable {
    private final Socket soc;
    private final AtomicReference<ScreenServer.Frame> latest;
    private final AtomicInteger clientCount;
    private final CopyOnWriteArrayList<ScreenClientHandler> clients;
    private int lastSeq = -1;
    private final CountDownLatch newFrameLatch = new CountDownLatch(1);
    private volatile boolean running = true;
    private long totalBytesSent = 0;
    private long startTime = System.currentTimeMillis();

    ScreenClientHandler(Socket soc, AtomicReference<ScreenServer.Frame> latest,
            AtomicInteger clientCount, CopyOnWriteArrayList<ScreenClientHandler> clients) {
        this.soc = soc;
        this.latest = latest;
        this.clientCount = clientCount;
        this.clients = clients;
    }

    void notifyNewFrame() {
        if (newFrameLatch.getCount() > 0) {
            newFrameLatch.countDown();
        }
    }

    @Override
    public void run() {
        try (var bos = new BufferedOutputStream(soc.getOutputStream(), 1 << 20);
                var out = new DataOutputStream(bos)) {

            System.out.println("Client handler started for " + soc.getRemoteSocketAddress());

            while (running && !soc.isClosed()) {
                var f = latest.get();

                if (f == null || f.seq() == lastSeq) {
                    try {
                        newFrameLatch.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }

                lastSeq = f.seq();

                // Gửi frame type + data
                out.writeByte(f.type()); // 0=Full, 1=Delta
                out.writeInt(f.width());
                out.writeInt(f.height());
                out.writeInt(f.data().length);
                out.write(f.data());
                out.flush();

                totalBytesSent += f.data().length + 9;

                // Log bandwidth mỗi 5 giây
                long elapsed = System.currentTimeMillis() - startTime;
                if (elapsed > 5000 && lastSeq % 150 == 0) {
                    double mbps = (totalBytesSent * 8.0 / 1_000_000) / (elapsed / 1000.0);
                    System.out.printf("Client %s: %.2f Mbps avg%n",
                            soc.getRemoteSocketAddress(), mbps);
                }
            }
        } catch (Exception e) {
            System.err.println("Client error: " + e.getMessage());
        } finally {
            close();
        }
    }

    void close() {
        running = false;
        clients.remove(this);
        clientCount.decrementAndGet();
        try {
            if (!soc.isClosed()) {
                soc.close();
            }
        } catch (IOException e) {
            // Ignore
        }
        long elapsed = System.currentTimeMillis() - startTime;
        double totalMB = totalBytesSent / (1024.0 * 1024.0);
        System.out.printf("Client disconnected. Total data: %.2f MB in %d sec. Remaining: %d%n",
                totalMB, elapsed / 1000, clientCount.get());
    }
}

public class ScreenServerApp {
    public static void main(String[] args) throws Exception {
        new ScreenServer().start();
    }
}