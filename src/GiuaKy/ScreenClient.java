package GiuaKy;

import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.*;
import java.net.Socket;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;

public class ScreenClient extends JFrame {
    private final JLabel screenLabel;
    private final JLabel statusLabel;
    private BufferedImage displayImage;
    private int[] currentPixels; // Lưu pixels hiện tại cho delta decoding
    private volatile boolean running = true;

    // Statistics
    private long framesReceived = 0;
    private long bytesReceived = 0;
    private long startTime = System.currentTimeMillis();
    private int fullFrames = 0;
    private int deltaFrames = 0;

    public ScreenClient(String serverHost, int serverPort) {
        super("Screen Client - Connected to " + serverHost);
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout());

        // Panel hiển thị screen
        screenLabel = new JLabel();
        screenLabel.setHorizontalAlignment(JLabel.CENTER);
        screenLabel.setBackground(Color.BLACK);
        screenLabel.setOpaque(true);
        add(new JScrollPane(screenLabel), BorderLayout.CENTER);

        // Status bar
        statusLabel = new JLabel("Connecting...");
        statusLabel.setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 10));
        add(statusLabel, BorderLayout.SOUTH);

        Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
        int width = screenSize.width;
        int height = screenSize.height;

        // Áp dụng cho JFrame
        setSize(width, height);
        setLocationRelativeTo(null);
        setVisible(true);

        // Bắt đầu nhận frames trong thread riêng
        new Thread(() -> connectAndReceive(serverHost, serverPort)).start();

        // Update statistics mỗi 2 giây
        new Thread(this::updateStatistics).start();
    }

    private void connectAndReceive(String host, int port) {
        try (Socket socket = new Socket(host, port);
                BufferedInputStream bis = new BufferedInputStream(socket.getInputStream(), 1 << 20);
                DataInputStream in = new DataInputStream(bis)) {

            socket.setTcpNoDelay(true);
            socket.setReceiveBufferSize(1 << 20);

            statusLabel.setText("Connected to " + host + ":" + port);
            System.out.println("Connected to server: " + host + ":" + port);

            while (running) {
                try {
                    // Đọc frame header
                    byte frameType = in.readByte(); // 0=Full, 1=Delta
                    int width = in.readInt();
                    int height = in.readInt();
                    int dataLen = in.readInt();

                    // Đọc frame data
                    byte[] frameData = new byte[dataLen];
                    in.readFully(frameData);

                    bytesReceived += dataLen + 9;
                    framesReceived++;

                    // Decode frame dựa trên type
                    BufferedImage frame;
                    if (frameType == 0) {
                        // Full frame - decode JPEG
                        frame = decodeFullFrame(frameData, width, height);
                        fullFrames++;
                    } else {
                        // Delta frame - apply changes
                        frame = decodeDeltaFrame(frameData, width, height);
                        deltaFrames++;
                    }

                    // Hiển thị frame
                    if (frame != null) {
                        displayFrame(frame);
                    }

                } catch (EOFException e) {
                    System.out.println("Server closed connection");
                    break;
                }
            }

        } catch (Exception e) {
            System.err.println("Connection error: " + e.getMessage());
            e.printStackTrace();
            statusLabel.setText("Disconnected: " + e.getMessage());
        }
    }

    private BufferedImage decodeFullFrame(byte[] jpegData, int width, int height) {
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(jpegData);
            BufferedImage img = ImageIO.read(bais);

            if (img == null) {
                System.err.println("Failed to decode JPEG");
                return null;
            }

            // Chuyển sang TYPE_INT_RGB để dễ xử lý pixels
            if (img.getType() != BufferedImage.TYPE_INT_RGB) {
                BufferedImage converted = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = converted.createGraphics();
                g.drawImage(img, 0, 0, null);
                g.dispose();
                img = converted;
            }

            // Lưu pixels cho delta frames sau này
            currentPixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData().clone();
            displayImage = img;

            return img;

        } catch (Exception e) {
            System.err.println("Error decoding full frame: " + e.getMessage());
            return null;
        }
    }

    private BufferedImage decodeDeltaFrame(byte[] compressedDelta, int width, int height) {
        try {
            if (currentPixels == null || displayImage == null) {
                System.err.println("No base frame for delta - skipping");
                return null;
            }

            // Giải nén delta data
            Inflater inflater = new Inflater();
            inflater.setInput(compressedDelta);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];

            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                bos.write(buffer, 0, count);
            }
            inflater.end();

            byte[] deltaData = bos.toByteArray();
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(deltaData));

            // Đọc số pixels thay đổi
            int changeCount = dis.readInt();

            // Tạo bản copy của pixels hiện tại
            int[] newPixels = currentPixels.clone();

            // Apply changes
            for (int i = 0; i < changeCount; i++) {
                int index = dis.readInt(); // Vị trí pixel
                int color = dis.readInt(); // Màu mới

                if (index >= 0 && index < newPixels.length) {
                    newPixels[index] = color;
                }
            }

            // Cập nhật current pixels
            currentPixels = newPixels;

            // Tạo BufferedImage mới từ pixels
            BufferedImage newImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            int[] destPixels = ((DataBufferInt) newImage.getRaster().getDataBuffer()).getData();
            System.arraycopy(newPixels, 0, destPixels, 0, newPixels.length);

            displayImage = newImage;
            return newImage;

        } catch (Exception e) {
            System.err.println("Error decoding delta frame: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    private void displayFrame(BufferedImage frame) {
        if (frame == null)
            return;

        // Scale image để fit window nếu cần
        ImageIcon icon = new ImageIcon(frame);

        // Nếu ảnh lớn hơn window, scale down
        int maxWidth = getWidth() - 50;
        int maxHeight = getHeight() - 100;

        if (frame.getWidth() > maxWidth || frame.getHeight() > maxHeight) {
            double scale = Math.min(
                    (double) maxWidth / frame.getWidth(),
                    (double) maxHeight / frame.getHeight());
            int scaledW = (int) (frame.getWidth() * scale);
            int scaledH = (int) (frame.getHeight() * scale);

            Image scaled = frame.getScaledInstance(scaledW, scaledH, Image.SCALE_FAST);
            icon = new ImageIcon(scaled);
        }

        screenLabel.setIcon(icon);
    }

    private void updateStatistics() {
        while (running) {
            try {
                Thread.sleep(2000);

                long elapsed = (System.currentTimeMillis() - startTime) / 1000;
                if (elapsed > 0) {
                    double fps = framesReceived / (double) elapsed;
                    double mbps = (bytesReceived * 8.0 / 1_000_000) / elapsed;
                    double avgFrameSize = bytesReceived / (double) Math.max(1, framesReceived);
                    double deltaRatio = deltaFrames / (double) Math.max(1, framesReceived) * 100;

                    String stats = String.format(
                            "FPS: %.1f | Bandwidth: %.2f Mbps | Avg frame: %.1f KB | " +
                                    "Frames: %d (Full: %d, Delta: %d = %.0f%%) | Total: %.2f MB",
                            fps, mbps, avgFrameSize / 1024,
                            framesReceived, fullFrames, deltaFrames, deltaRatio,
                            bytesReceived / (1024.0 * 1024.0));

                    statusLabel.setText(stats);

                    if (framesReceived % 100 == 0) {
                        System.out.println(stats);
                    }
                }

            } catch (InterruptedException e) {
                break;
            }
        }
    }

    public void shutdown() {
        running = false;
        dispose();
    }

    public static void main(String[] args) {
        // Cấu hình
        String serverHost = "192.168.209.130";
        int serverPort = 2345;

        System.out.println("Starting Screen Client...");
        System.out.println("Connecting to: " + serverHost + ":" + serverPort);
        System.out.println("Press Ctrl+C to exit\n");

        // Tạo clients
        SwingUtilities.invokeLater(() -> {
            ScreenClient client = new ScreenClient(serverHost, serverPort);

            // Shutdown hook
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("\nShutting down client...");
                client.shutdown();
            }));
        });
    }
}
