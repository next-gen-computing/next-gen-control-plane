package com.nextgen.controlplane.spring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Controller serving the multi-page embedded control-plane web console directly from classpath bytes.
 *
 * <p>Dedicated routes:
 * <ul>
 *   <li>{@code /}, {@code /dashboard}, {@code /index}, {@code /index.html}, {@code /ui} — Cluster Overview &amp; Quick Prime Demo</li>
 *   <li>{@code /prime}, {@code /prime-demo} — Distributed Prime Number Calculation Demo</li>
 *   <li>{@code /workloads}, {@code /tasks} — Custom Folder/Script/Dataset Runner</li>
 *   <li>{@code /nodes}, {@code /fleet} — Cluster Worker Fleet &amp; Live Task Timers</li>
 *   <li>{@code /scanner}, {@code /radar} — 3D Green Airspace Radar &amp; Worker Onboarding</li>
 *   <li>{@code /logs}, {@code /events} — Live Audit Log &amp; Multi-Laptop Join Guide</li>
 * </ul>
 *
 * <p>Serving bytes directly bypasses Spring MVC view resolution and prevents circular view-path loops.
 */
@Controller
public class DashboardWebController {

    private static final Logger LOG = LoggerFactory.getLogger(DashboardWebController.class);

    private final byte[] dashboardHtml;
    private final byte[] primeHtml;
    private final byte[] workloadsHtml;
    private final byte[] nodesHtml;
    private final byte[] scannerHtml;
    private final byte[] logsHtml;
    private final byte[] consoleCss;
    private final byte[] consoleCommonJs;
    private final byte[] radarScannerJs;

    public DashboardWebController() {
        this.dashboardHtml = loadClasspathResource("static/dashboard.html", "Dashboard page");
        this.primeHtml = loadClasspathResource("static/prime.html", "Prime Demo page");
        this.workloadsHtml = loadClasspathResource("static/workloads.html", "Workloads page");
        this.nodesHtml = loadClasspathResource("static/nodes.html", "Nodes page");
        this.scannerHtml = loadClasspathResource("static/scanner.html", "Scanner page");
        this.logsHtml = loadClasspathResource("static/logs.html", "Logs page");
        this.consoleCss = loadClasspathResource("static/css/console.css", "Console CSS");
        this.consoleCommonJs = loadClasspathResource("static/js/console-common.js", "Console Common JS");
        this.radarScannerJs = loadClasspathResource("static/js/radar-scanner.js", "Radar Scanner JS");
    }

    private static byte[] loadClasspathResource(String path, String description) {
        try {
            ClassPathResource resource = new ClassPathResource(path);
            if (resource.exists()) {
                try (InputStream is = resource.getInputStream()) {
                    byte[] bytes = StreamUtils.copyToByteArray(is);
                    LOG.info("Loaded {} into memory ({} bytes)", description, bytes.length);
                    return bytes;
                }
            } else {
                LOG.warn("{} not found on classpath at {}", description, path);
            }
        } catch (IOException e) {
            LOG.error("Failed to read {} from classpath", description, e);
        }
        return new byte[0];
    }

    private ResponseEntity<byte[]> htmlResponse(byte[] content, String label) {
        if (content.length == 0) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_HTML)
                    .body(("<h1>404 — " + label + " not found</h1>").getBytes(StandardCharsets.UTF_8));
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "html", StandardCharsets.UTF_8));
        headers.setCacheControl("no-cache, no-store, must-revalidate");
        return new ResponseEntity<>(content, headers, HttpStatus.OK);
    }

    private ResponseEntity<byte[]> assetResponse(byte[] content, String type, String subtype, String label) {
        if (content.length == 0) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(("404 — " + label + " not found").getBytes(StandardCharsets.UTF_8));
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(type, subtype, StandardCharsets.UTF_8));
        headers.setCacheControl("no-cache, must-revalidate");
        return new ResponseEntity<>(content, headers, HttpStatus.OK);
    }

    @GetMapping(value = {"/", "/index", "/index.html", "/dashboard", "/dashboard/**", "/ui", "/ui/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getDashboard() {
        return htmlResponse(dashboardHtml, "Dashboard");
    }

    @GetMapping(value = {"/prime", "/prime/**", "/prime-demo", "/prime-demo/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getPrimeDemo() {
        return htmlResponse(primeHtml, "Prime Demo");
    }

    @GetMapping(value = {"/workloads", "/workloads/**", "/tasks", "/tasks/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getWorkloads() {
        return htmlResponse(workloadsHtml, "Workloads");
    }

    @GetMapping(value = {"/nodes", "/nodes/**", "/fleet", "/fleet/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getNodes() {
        return htmlResponse(nodesHtml, "Nodes");
    }

    @GetMapping(value = {"/scanner", "/scanner/**", "/radar", "/radar/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getScanner() {
        return htmlResponse(scannerHtml, "Scanner");
    }

    @GetMapping(value = {"/logs", "/logs/**", "/events", "/events/**"}, produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    public ResponseEntity<byte[]> getLogs() {
        return htmlResponse(logsHtml, "Logs");
    }

    @GetMapping(value = "/css/console.css", produces = "text/css")
    @ResponseBody
    public ResponseEntity<byte[]> getConsoleCss() {
        return assetResponse(consoleCss, "text", "css", "console.css");
    }

    @GetMapping(value = "/js/console-common.js", produces = "application/javascript")
    @ResponseBody
    public ResponseEntity<byte[]> getConsoleCommonJs() {
        return assetResponse(consoleCommonJs, "application", "javascript", "console-common.js");
    }

    @GetMapping(value = {"/js/radar-scanner.js", "/radar-scanner.js"}, produces = "application/javascript")
    @ResponseBody
    public ResponseEntity<byte[]> getRadarScannerJs() {
        return assetResponse(radarScannerJs, "application", "javascript", "radar-scanner.js");
    }
}
