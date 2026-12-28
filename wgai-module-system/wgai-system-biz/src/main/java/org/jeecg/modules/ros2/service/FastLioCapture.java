package org.jeecg.modules.ros2.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** One bounded ROS observer per navigation capture. Never holds the localization sample lock. */
@Component
public class FastLioCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DELAY = "fastlio-delay.json", TRACE = "fastlio-internal.txt";
    private String id;
    private Process observer;
    private Path dir;
    private Map<String,Object> last;

    public synchronized void start(Map<String,Object> state) {
        close();
        id = (String)state.get("captureId");
        state.put("combined", true);
        String status = "unavailable";
        try {
            dir = Files.createTempDirectory("nav-lio-");
            try (InputStream in = getClass().getResourceAsStream("/ros2/fastlio_page.py")) {
                if (in == null) throw new IOException("Missing fastlio_page.py");
                Files.copy(in, dir.resolve("probe.py"));
            }
            observer = launch(dir, ((Number)state.get("maxSeconds")).intValue());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (observer.isAlive() && System.nanoTime() < deadline) {
                if (Files.exists(dir.resolve("ready"))) break;
                Thread.sleep(50);
            }
            if (observer.isAlive()) status = Files.exists(dir.resolve("ready")) ? "ready" :
                    Files.exists(dir.resolve("external")) ? "external" : "waiting";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | SecurityException e) {
            status = "unavailable";
        }
        state.put("fastLioStatus",status);
    }

    Process launch(Path folder, int seconds) throws IOException {
        return new ProcessBuilder("/bin/bash","-c",
                "source /home/lio_ws/install/setup.bash >/dev/null && exec python3 -B probe.py \"$1\"",
                "fastlio-observer", Integer.toString(seconds))
                .directory(folder.toFile()).redirectErrorStream(true)
                .redirectOutput(folder.resolve("observer.log").toFile()).start();
    }

    private void stop() {
        if (observer == null) return;
        try {
            observer.getOutputStream().close(); // EOF tells the probe to finalize the current window
            if (!observer.waitFor(4, TimeUnit.SECONDS)) observer.destroyForcibly();
        } catch (InterruptedException interrupted) {
            observer.destroyForcibly();
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            observer.destroyForcibly();
        }
        observer = null;
    }

    private byte[] read(String name, int limit) {
        if (dir == null) return null;
        Path file = dir.resolve(name);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= limit)
                return Files.readAllBytes(file);
        } catch (IOException ignored) { /* retain the navigation trace even when ROS is unavailable */ }
        return null;
    }

    private static void entry(ZipOutputStream zip, String name, byte[] data) throws IOException {
        if (data == null) return;
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    public synchronized Map<String,Object> finish(Map<String,Object> nav) {
        if (!nav.get("captureId").equals(id)) throw new IllegalArgumentException("采集编号不匹配或后端已重启");
        if (last != null) return last;
        stop();
        byte[] delay = read(DELAY, 8000000), trace = read(TRACE, 8100000), marker = read("status",512);
        String status = delay == null || marker == null ? "unavailable" : new String(marker,StandardCharsets.UTF_8);
        if ("ok".equals(status) && (trace == null || trace.length == 0)) status = "missing_internal";
        byte[] runtime = read("amcl-runtime.json", 512000);
        byte[] tf = read("tf.jsonl", 16000000);
        byte[] scan = read("scan.jsonl", 48000000);
        byte[] poses = read("amcl-pose.jsonl", 8000000);
        if ("ok".equals(status) && (runtime == null || tf == null || tf.length == 0 ||
                scan == null || scan.length == 0 || poses == null)) status = "missing_localization";
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("navigation-capture.json"));
                com.fasterxml.jackson.core.JsonGenerator json=JSON.getFactory().createGenerator(zip);
                json.disable(com.fasterxml.jackson.core.JsonGenerator.Feature.AUTO_CLOSE_TARGET);
                try(com.fasterxml.jackson.core.JsonGenerator out=json) { JSON.writeValue(out,nav); }
                zip.closeEntry();
                entry(zip, DELAY, delay);
                entry(zip, TRACE, trace);
                entry(zip, "amcl-runtime.json", runtime);
                entry(zip, "lattice-runtime.json", read("lattice-runtime.json", 64000));
                entry(zip, "global-costmap.jsonl", read("global-costmap.jsonl", 8000000));
                entry(zip, "tf.jsonl", tf);
                entry(zip, "scan.jsonl", scan);
                entry(zip, "amcl-pose.jsonl", poses);
                entry(zip, "fastlio-status.txt", status.getBytes(StandardCharsets.UTF_8));
            }
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("startedEpochMs",nav.get("startedEpochMs"));
            result.put("fastLioStatus",status);
            result.put("zipBase64",Base64.getEncoder().encodeToString(bytes.toByteArray()));
            last = result;
            cleanup();
            return result;
        } catch (IOException e) {
            throw new IllegalArgumentException("诊断打包失败，请重试下载", e);
        }
    }

    private void cleanup() {
        if (dir == null) return;
        for (String file : Arrays.asList("probe.py","observer.log","ready","external","status","delay.tmp",DELAY,TRACE,
                "lattice-runtime.json","global-costmap.jsonl","amcl-runtime.json","tf.jsonl","scan.jsonl","amcl-pose.jsonl","")) {
            try { Files.deleteIfExists(dir.resolve(file)); } catch (IOException ignored) { }
        }
        dir = null;
    }

    @PreDestroy
    public synchronized void close() {
        stop();
        cleanup();
        id = null;
        last = null;
    }
}
