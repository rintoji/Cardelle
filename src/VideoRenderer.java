import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class VideoRenderer {

    @FunctionalInterface
    public interface RenderListener {
        void onProgress(String statusMessage, double progress);
    }

    private final TransitionManager transitionManager;

    public VideoRenderer(TransitionManager transitionManager) {
        this.transitionManager = (transitionManager != null) ? transitionManager : new TransitionManager();
    }

    public TransitionManager getTransitionManager() {
        return transitionManager;
    }

    public File resolveOutputFile(List<MediaManager.SlideItem> slides, File audioFile, String requestedName) {
        String raw = (requestedName == null) ? "" : requestedName.trim();
        String cleaned = raw.replaceAll("[/\\\\]+", "_").replaceAll("[^a-zA-Z0-9._\\- ]", "_").trim();
        if (cleaned.isEmpty()) {
            cleaned = "cardelle_output";
        }
        if (!cleaned.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            cleaned = cleaned + ".mp4";
        }

        String home = System.getProperty("user.home", ".");
        Path videosDir = Paths.get(home, "Videos");
        Path musicDir = Paths.get(home, "Music");

        if (Files.isDirectory(videosDir)) {
            return videosDir.resolve(cleaned).toFile();
        }
        if (audioFile != null && audioFile.getParentFile() != null && audioFile.getParentFile().isDirectory()) {
            return new File(audioFile.getParentFile(), cleaned);
        }
        if (slides != null) {
            for (MediaManager.SlideItem item : slides) {
                if (item != null && item.imageFile() != null && item.imageFile().getParentFile() != null
                        && item.imageFile().getParentFile().isDirectory()) {
                    return new File(item.imageFile().getParentFile(), cleaned);
                }
            }
        }
        if (Files.isDirectory(musicDir)) {
            return musicDir.resolve(cleaned).toFile();
        }
        return new File(cleaned);
    }

    public double probeAudioDurationSeconds(File audioFile) throws Exception {
        if (audioFile == null || !audioFile.exists() || !audioFile.isFile()) {
            throw new IllegalArgumentException("A valid audio or video file is required.");
        }

        ProcessBuilder pb = new ProcessBuilder(
                "ffprobe",
                "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                audioFile.getAbsolutePath()
        );
        pb.redirectErrorStream(true);

        Process process = pb.start();
        String line;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            line = reader.readLine();
        }

        int exitCode = process.waitFor();
        if (exitCode != 0 || line == null || line.isBlank()) {
            throw new IllegalStateException("ffprobe failed with exit code " + exitCode);
        }

        double duration = Double.parseDouble(line.trim());
        if (duration <= 0) {
            throw new IllegalStateException("Invalid audio duration: " + duration);
        }
        return duration;
    }

    public void render(
            List<MediaManager.SlideItem> slides,
            File audioFile,
            File outputFile,
            double secondsPerSlide,
            RenderListener listener
    ) throws Exception {
        render(slides, audioFile, outputFile, secondsPerSlide, false, false, listener);
    }

    public void render(
            List<MediaManager.SlideItem> slides,
            File audioFile,
            File outputFile,
            double secondsPerSlide,
            boolean blurTrack,
            RenderListener listener
    ) throws Exception {
        render(slides, audioFile, outputFile, secondsPerSlide, blurTrack, false, listener);
    }

    public void render(
            List<MediaManager.SlideItem> slides,
            File audioFile,
            File outputFile,
            double secondsPerSlide,
            boolean blurTrack,
            boolean includeLogo,
            RenderListener listener
    ) throws Exception {
        render(slides, audioFile, outputFile, secondsPerSlide, blurTrack, includeLogo, null, listener);
    }

    public void render(
            List<MediaManager.SlideItem> slides,
            File audioFile,
            File outputFile,
            double secondsPerSlide,
            boolean blurTrack,
            boolean includeLogo,
            Color backgroundColor,
            RenderListener listener
    ) throws Exception {
        if (slides == null || slides.isEmpty()) {
            throw new IllegalArgumentException("Add images or color cards (Ctrl+N) before rendering.");
        }
        if (audioFile == null || !audioFile.exists()) {
            throw new IllegalArgumentException("An audio or video file is required to render.");
        }
        if (outputFile == null) {
            throw new IllegalArgumentException("Output MP4 file path is required.");
        }

        emit(listener, "Measuring audio length...", 0.04);
        double audioDuration = probeAudioDurationSeconds(audioFile);
        double slideDur = Math.max(1.0, secondsPerSlide);
        int totalSlides = Math.max(1, (int) Math.ceil(audioDuration / slideDur));
        Color bg = (backgroundColor != null) ? backgroundColor : new Color(26, 26, 30);

        Path workDir = Files.createTempDirectory("cardelle_render_");
        try {
            if (outputFile.getParentFile() != null) {
                Files.createDirectories(outputFile.getParentFile().toPath());
            }

            emit(listener, "Rendering 3D cards...", 0.08);
            File assembledVideo = workDir.resolve("assembled.mp4").toFile();
            render3dCardVideo(slides, assembledVideo, audioDuration, slideDur, totalSlides, bg, blurTrack, includeLogo, listener);

            File logoFile = includeLogo ? transitionManager.writeCardelleLogoPng(workDir) : null;

            emit(listener, "Finishing video + muxing audio...", 0.92);
            muxFinalOutput(assembledVideo, audioFile, logoFile, outputFile, audioDuration, blurTrack);

            emit(listener, "Saved: " + outputFile.getAbsolutePath()
                    + (blurTrack ? " [Full Blur]" : "")
                    + (includeLogo ? " [Cardelle Logo]" : "")
                    + " • 3D card showcase (" + totalSlides + " cards)", 1.0);
        } finally {
            cleanupTempDir(workDir);
        }
    }

    /**
     * Renders the full "3D card showcase" video by streaming raw frames to ffmpeg.
     * Cards play in order and loop until the audio ends. The first card flies in and
     * the final card flies out for a clean intro/outro.
     */
    private void render3dCardVideo(
            List<MediaManager.SlideItem> slides,
            File outFile,
            double audioDuration,
            double slideDur,
            int totalSlides,
            Color background,
            boolean blurTrack,
            boolean includeLogo,
            RenderListener listener
    ) throws Exception {
        int width = transitionManager.getWidth();
        int height = transitionManager.getHeight();
        int fps = 30;
        int framesPerSlide = Math.max(1, (int) Math.round(slideDur * fps));
        int totalFrames = Math.max(1, (int) Math.ceil(audioDuration * fps));
        int transitionFrames = Math.max(10, Math.min(framesPerSlide / 3, (int) Math.round(fps * 0.55))); // smooth handoff
        int introFrames = Math.min((int) Math.round(fps * 0.9), Math.max(12, totalFrames / 4));
        int outroFrames = Math.min((int) Math.round(fps * 0.9), Math.max(12, totalFrames / 4));

        // Preload source images once.
        List<BufferedImage> sources = new ArrayList<>(slides.size());
        for (MediaManager.SlideItem item : slides) {
            if (item.isColorCard()) {
                sources.add(null);
            } else {
                File imgFile = item.imageFile();
                if (imgFile == null || !imgFile.exists()) {
                    throw new IllegalStateException("Missing image file: " + imgFile);
                }
                BufferedImage src = ImageIO.read(imgFile);
                if (src == null) {
                    throw new IllegalStateException("Unsupported image file: " + imgFile);
                }
                sources.add(src);
            }
        }

        // Pipe raw RGB frames to ffmpeg.
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-y");
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("-vcodec");
        cmd.add("rawvideo");
        cmd.add("-pix_fmt");
        cmd.add("rgb24");
        cmd.add("-s");
        cmd.add(width + "x" + height);
        cmd.add("-r");
        cmd.add(String.valueOf(fps));
        cmd.add("-i");
        cmd.add("-");
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("fast");
        cmd.add("-crf");
        cmd.add("18");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-an");
        cmd.add(outFile.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        StringBuilder log = new StringBuilder();
        Thread logThread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (log.length() < 4000) {
                        log.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, "cardelle-ffmpeg-log");
        logThread.setDaemon(true);
        logThread.start();

        int[] pixels = new int[width * height];
        byte[] rgb = new byte[width * height * 3];
        BufferedImage frameImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

        try (OutputStream os = process.getOutputStream()) {
            for (int frame = 0; frame < totalFrames; frame++) {
                int slideIndex = (frame / framesPerSlide) % slides.size();
                int localFrame = frame % framesPerSlide;
                double t = (double) localFrame / Math.max(1, framesPerSlide); // 0..1 within the card's slot

                // Slower, readable tilt motion.
                double baseNx = 0.55 * Math.sin(2.0 * Math.PI * (t * 0.75 + slideIndex * 0.13));
                double baseNy = 0.32 * Math.cos(2.0 * Math.PI * (t * 0.60 + 0.10));

                java.awt.Graphics2D g = frameImage.createGraphics();
                g.setColor(background != null ? background : new Color(26, 26, 30));
                g.fillRect(0, 0, width, height);

                // Smooth handoff: outgoing card drifts left/fades while next drifts in from right.
                boolean inTransition = localFrame >= (framesPerSlide - transitionFrames)
                        && (frame + (framesPerSlide - localFrame)) < totalFrames; // not past the very end
                if (inTransition) {
                    int nextIndex = (slideIndex + 1) % slides.size();
                    double p = (double) (localFrame - (framesPerSlide - transitionFrames)) / Math.max(1, transitionFrames);
                    double e = easeInOut(p);

                    drawCardAt(g, slides.get(slideIndex), sources.get(slideIndex), width, height,
                            baseNx, baseNy, t,
                            -e * width * 0.28, e * height * 0.02, 1.0 - e * 0.06, -e * 5.0, (float) (1.0 - e));

                    // Incoming card uses its own early motion.
                    double tNext = 0.0;
                    double nxNext = 0.55 * Math.sin(2.0 * Math.PI * (tNext * 0.75 + nextIndex * 0.13));
                    double nyNext = 0.32 * Math.cos(2.0 * Math.PI * (tNext * 0.60 + 0.10));
                    drawCardAt(g, slides.get(nextIndex), sources.get(nextIndex), width, height,
                            nxNext + (1.0 - e) * 0.25, nyNext, tNext,
                            (1.0 - e) * width * 0.28, (1.0 - e) * -height * 0.02, 0.94 + e * 0.06, (1.0 - e) * 5.0, (float) e);
                } else {
                    drawCardAt(g, slides.get(slideIndex), sources.get(slideIndex), width, height,
                            baseNx, baseNy, t, 0, 0, 1.0, 0.0, 1.0f);
                }

                // Intro: first card flies in and "drops" into place.
                if (frame < introFrames) {
                    double p = 1.0 - ((double) frame / Math.max(1, introFrames)); // 1 -> 0
                    double e = easeOutCubic(p);
                    // redraw only the first card with an offset/scale for a clean intro
                    g.setColor(background != null ? background : new Color(26, 26, 30));
                    g.fillRect(0, 0, width, height);
                    double introScale = 0.82 + (1.0 - e) * 0.18;
                    float introAlpha = (float) Math.max(0.0, Math.min(1.0, 1.0 - (e * 0.85)));
                    drawCardAt(g, slides.get(slideIndex), sources.get(slideIndex), width, height,
                            baseNx + e * 0.35, baseNy - e * 0.25, t,
                            -e * width * 0.10, -e * height * 0.75, introScale, -10.0 * e, introAlpha);
                }

                // Outro: last shown card flies out.
                int framesFromEnd = totalFrames - 1 - frame;
                if (framesFromEnd < outroFrames) {
                    double p = 1.0 - ((double) framesFromEnd / Math.max(1, outroFrames)); // 1 -> 0
                    double e = easeInCubic(p);
                    g.setColor(background != null ? background : new Color(26, 26, 30));
                    g.fillRect(0, 0, width, height);
                    drawCardAt(g, slides.get(slideIndex), sources.get(slideIndex), width, height,
                            baseNx - e * 0.35, baseNy + e * 0.15, t,
                            e * width * 0.18, -e * height * 0.75, 1.0 - e * 0.18, 10.0 * e, (float) (1.0 - e));
                }

                g.dispose();

                writeRgb24(frameImage, pixels, rgb, os);

                if (frame % Math.max(1, fps / 2) == 0 || frame == totalFrames - 1) {
                    double prog = 0.08 + 0.80 * ((double) (frame + 1) / totalFrames);
                    emit(listener, String.format(
                            Locale.ROOT,
                            "Rendering card %d/%d (%s)%s%s...",
                            (frame / framesPerSlide) + 1,
                            totalSlides,
                            slides.get(slideIndex).displayName(),
                            blurTrack ? " [Blur]" : "",
                            includeLogo ? " [Logo]" : ""
                    ), prog);
                }
            }
        } catch (IOException io) {
            // If ffmpeg died early, surface its log below.
        }

        int exitCode = process.waitFor();
        try {
            logThread.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (exitCode != 0) {
            throw new IllegalStateException("FFmpeg exited with code " + exitCode + ":\n" + log);
        }
    }

    private void drawCardAt(
            java.awt.Graphics2D g,
            MediaManager.SlideItem item,
            BufferedImage src,
            int width,
            int height,
            double nx,
            double ny,
            double t,
            double offsetX,
            double offsetY,
            double scale,
            double rotDeg,
            float alpha
    ) {
        double shine = (t * 0.9);
        if (shine < 0) shine = 0;
        if (shine > 1) shine = 1;
        Cards.drawCard(g, src, item.solidColor(), width, height, nx, ny, shine, offsetX, offsetY, scale, rotDeg, alpha);
    }

    private static double easeInOut(double p) {
        double x = Math.max(0.0, Math.min(1.0, p));
        return x * x * (3.0 - 2.0 * x);
    }

    private static double easeOutCubic(double p) {
        double x = Math.max(0.0, Math.min(1.0, p));
        double inv = 1.0 - x;
        return 1.0 - inv * inv * inv;
    }

    private static double easeInCubic(double p) {
        double x = Math.max(0.0, Math.min(1.0, p));
        return x * x * x;
    }

    private void applyEdgeFade(BufferedImage frame, int localFrame, int framesPerSlide, int fps, Color bg) {
        int fadeFrames = Math.max(4, Math.min(framesPerSlide / 6, fps / 5)); // ~0.2s, capped
        int distFromStart = localFrame;
        int distFromEnd = framesPerSlide - 1 - localFrame;
        int dist = Math.min(distFromStart, distFromEnd);
        if (dist >= fadeFrames) {
            return;
        }
        float alpha = 1.0f - ((float) dist / (float) fadeFrames); // 1 at edge, 0 at fadeFrames
        alpha = Math.max(0f, Math.min(1f, alpha * 0.85f));
        if (alpha <= 0f) {
            return;
        }
        java.awt.Graphics2D g = frame.createGraphics();
        g.setColor(new Color(bg.getRed(), bg.getGreen(), bg.getBlue(), Math.round(alpha * 255)));
        g.fillRect(0, 0, frame.getWidth(), frame.getHeight());
        g.dispose();
    }

    private void writeRgb24(BufferedImage frame, int[] pixels, byte[] rgb, OutputStream os) throws IOException {
        int w = frame.getWidth();
        int h = frame.getHeight();
        frame.getRGB(0, 0, w, h, pixels, 0, w);
        int j = 0;
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            rgb[j++] = (byte) ((p >> 16) & 0xFF);
            rgb[j++] = (byte) ((p >> 8) & 0xFF);
            rgb[j++] = (byte) (p & 0xFF);
        }
        os.write(rgb);
    }

    private void muxFinalOutput(
            File videoClip,
            File audioFile,
            File logoFile,
            File outputFile,
            double audioDuration,
            boolean blurTrack
    ) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(videoClip.getAbsolutePath());
        cmd.add("-i");
        cmd.add(audioFile.getAbsolutePath());

        boolean hasLogo = (logoFile != null && logoFile.exists());
        if (hasLogo) {
            // A PNG is a single frame by default. Loop it so the watermark is
            // present for the entire video, not just the first frame.
            cmd.add("-loop");
            cmd.add("1");
            cmd.add("-i");
            cmd.add(logoFile.getAbsolutePath());
        }

        cmd.add("-t");
        cmd.add(String.format(Locale.ROOT, "%.3f", audioDuration));

        if (hasLogo) {
            double fadeDur = Math.min(3.0, Math.max(1.2, audioDuration / 4.0));
            double fadeOutStart = Math.max(0.0, audioDuration - fadeDur);
            String baseFilter = blurTrack
                    ? "[0:v]" + transitionManager.buildFullTrackBlurFilter() + "[vbase]"
                    : "[0:v]setsar=1[vbase]";
            String logoFilter = String.format(
                    Locale.ROOT,
                    ";[2:v]format=rgba,scale=180:-1:flags=lanczos,"
                            + "fade=t=in:st=0:d=%.3f:alpha=1,"
                            + "fade=t=out:st=%.3f:d=%.3f:alpha=1[logo];",
                    fadeDur, fadeOutStart, fadeDur
            );
            String fc = baseFilter
                    + logoFilter
                    + "[vbase][logo]overlay=(W-w)/2:(H-h)/2:format=auto,setsar=1[vfinal]";
            cmd.add("-filter_complex");
            cmd.add(fc);
            cmd.add("-map");
            cmd.add("[vfinal]");
            cmd.add("-map");
            cmd.add("1:a");
            cmd.add("-c:v");
            cmd.add("libx264");
            cmd.add("-preset");
            cmd.add("fast");
            cmd.add("-crf");
            cmd.add("18");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");
        } else if (blurTrack) {
            cmd.add("-vf");
            cmd.add(transitionManager.buildFullTrackBlurFilter());
            cmd.add("-map");
            cmd.add("0:v");
            cmd.add("-map");
            cmd.add("1:a");
            cmd.add("-c:v");
            cmd.add("libx264");
            cmd.add("-preset");
            cmd.add("fast");
            cmd.add("-crf");
            cmd.add("18");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");
        } else {
            cmd.add("-map");
            cmd.add("0:v");
            cmd.add("-map");
            cmd.add("1:a");
            cmd.add("-c:v");
            cmd.add("copy");
        }

        cmd.addAll(List.of(
                "-c:a", "aac",
                "-b:a", "192k",
                "-shortest",
                outputFile.getAbsolutePath()
        ));
        runCommand(cmd);
    }

    private File createConcatList(Path workDir, List<File> files) throws Exception {
        File listFile = workDir.resolve("concat.txt").toFile();
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            sb.append("file '").append(f.getAbsolutePath().replace("'", "'\\''")).append("'\n");
        }
        Files.writeString(listFile.toPath(), sb.toString(), StandardCharsets.UTF_8);
        return listFile;
    }

    public void openVideoWindow(File videoFile) {
        if (videoFile == null || !videoFile.exists()) {
            return;
        }

        List<List<String>> candidates = List.of(
                List.of("mpv", "--loop=inf", videoFile.getAbsolutePath()),
                List.of("ffplay", "-autoexit", "-loop", "0", "-window_title", "Cardelle Player", videoFile.getAbsolutePath()),
                List.of("xdg-open", videoFile.getAbsolutePath())
        );

        for (List<String> cmd : candidates) {
            if (!isCommandAvailable(cmd.get(0))) {
                continue;
            }
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.inheritIO();
                pb.start();
                return;
            } catch (Exception ignored) {
            }
        }
    }

    private boolean isCommandAvailable(String binary) {
        try {
            Process check = new ProcessBuilder("sh", "-c", "command -v " + binary).start();
            return check.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void runCommand(List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        StringBuilder log = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (log.length() < 4000) {
                    log.append(line).append('\n');
                }
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("FFmpeg exited with code " + exitCode + ":\n" + log);
        }
    }

    private void cleanupTempDir(Path workDir) {
        try {
            if (Files.exists(workDir)) {
                try (var stream = Files.walk(workDir)) {
                    stream.sorted((a, b) -> b.compareTo(a))
                            .forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (Exception ignored) {
                                }
                            });
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void emit(RenderListener listener, String msg, double progress) {
        if (listener != null) {
            listener.onProgress(msg, Math.max(0.0, Math.min(1.0, progress)));
        }
    }
}