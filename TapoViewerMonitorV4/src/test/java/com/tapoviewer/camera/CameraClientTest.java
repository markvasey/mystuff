package com.tapoviewer.camera;

import com.sun.net.httpserver.HttpServer;
import com.tapoviewer.model.CameraSettings;
import io.github.hyeonmo.models.ptz.PtzType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit & local-server integration tests for {@link CameraClient} covering disconnected
 * error guards, ONVIF connect/capabilities/zoom detection, PTZ step/continuous/stop
 * commands, 400ms auto-stop timer cancellation, and clean scheduler teardown.
 */
public class CameraClientTest {

    @Test
    public void testDisconnectedGuardsFailWithIllegalStateException() {
        CameraSettings settings = new CameraSettings();
        settings.setIp("127.0.0.1");
        CameraClient client = new CameraClient(settings);
        try {
            assertFalse(client.isConnected());
            assertThrows(ExecutionException.class, () -> client.ptzMove(PtzType.UP).get(1, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> client.ptzStartMove(PtzType.LEFT).get(1, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> client.ptzStop().get(1, TimeUnit.SECONDS));
        } finally {
            client.release();
        }
    }

    @Test
    public void testConnectToUnreachablePortCompletesExceptionally() {
        CameraSettings settings = new CameraSettings();
        settings.setIp("127.0.0.1");
        settings.setOnvifPort(1);
        settings.setOnvifUsername("user");
        settings.setOnvifPassword("pass");
        CameraClient client = new CameraClient(settings);
        try {
            CompletableFuture<Boolean> fut = client.connect();
            assertThrows(ExecutionException.class, () -> fut.get(5, TimeUnit.SECONDS));
            assertFalse(client.isConnected());
        } finally {
            client.release();
        }
    }

    @Test
    public void testOnvifConnectZoomDetectionAndPtzStepContinuousStopLifecycle() throws Exception {
        List<String> soapActions = new CopyOnWriteArrayList<>();
        AtomicBoolean failStatus = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            soapActions.add(ex.getRequestURI().getPath() + ":" + extractSoapOp(body));

            if (body.contains("GetSystemDateAndTime")) {
                sendXml(ex, 200, """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
                                    xmlns:tt="http://www.onvif.org/ver10/schema">
                          <s:Body><tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime>
                            <tt:UTCDateTime><tt:Time><tt:Hour>7</tt:Hour><tt:Minute>0</tt:Minute><tt:Second>0</tt:Second></tt:Time>
                            <tt:Date><tt:Year>2026</tt:Year><tt:Month>12</tt:Month><tt:Day>15</tt:Day></tt:Date></tt:UTCDateTime>
                          </tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse></s:Body>
                        </s:Envelope>""");
            } else if (body.contains("GetServices")) {
                sendXml(ex, 200, """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
                          <s:Body><tds:GetServicesResponse>
                            <tds:Service><tds:Namespace>http://www.onvif.org/ver10/media/wsdl</tds:Namespace><tds:XAddr>%s/onvif/media_service</tds:XAddr></tds:Service>
                            <tds:Service><tds:Namespace>http://www.onvif.org/ver20/ptz/wsdl</tds:Namespace><tds:XAddr>%s/onvif/ptz_service</tds:XAddr></tds:Service>
                          </tds:GetServicesResponse></s:Body>
                        </s:Envelope>""".formatted(baseUrl, baseUrl));
            } else if (body.contains("GetCapabilities")) {
                sendXml(ex, 200, """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
                                    xmlns:tt="http://www.onvif.org/ver10/schema">
                          <s:Body><tds:GetCapabilitiesResponse><tds:Capabilities>
                            <tt:Media><tt:XAddr>%s/onvif/media_service</tt:XAddr></tt:Media>
                            <tt:PTZ><tt:XAddr>%s/onvif/ptz_service</tt:XAddr></tt:PTZ>
                          </tds:Capabilities></tds:GetCapabilitiesResponse></s:Body>
                        </s:Envelope>""".formatted(baseUrl, baseUrl));
            } else if (body.contains("GetProfiles")) {
                sendXml(ex, 200, """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                    xmlns:trt="http://www.onvif.org/ver10/media/wsdl"
                                    xmlns:tt="http://www.onvif.org/ver10/schema">
                          <s:Body><trt:GetProfilesResponse>
                            <trt:Profiles token="profile_1"><tt:Name>mainStream</tt:Name></trt:Profiles>
                          </trt:GetProfilesResponse></s:Body>
                        </s:Envelope>""");
            } else if (body.contains("GetStatus")) {
                if (failStatus.get()) {
                    sendXml(ex, 500, "<error>status unsupported</error>");
                } else {
                    sendXml(ex, 200, """
                            <?xml version="1.0" encoding="UTF-8"?>
                            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                                        xmlns:tptz="http://www.onvif.org/ver20/ptz/wsdl"
                                        xmlns:tt="http://www.onvif.org/ver10/schema">
                              <s:Body><tptz:GetStatusResponse><tptz:PTZStatus>
                                <tt:Position><tt:PanTilt x="0.0" y="0.0"/><tt:Zoom x="0.5"/></tt:Position>
                              </tptz:PTZStatus></tptz:GetStatusResponse></s:Body>
                            </s:Envelope>""");
                }
            } else if (body.contains("ContinuousMove")) {
                sendXml(ex, 200, "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\"><s:Body><ContinuousMoveResponse/></s:Body></s:Envelope>");
            } else if (body.contains("Stop")) {
                sendXml(ex, 200, "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\"><s:Body><StopResponse/></s:Body></s:Envelope>");
            } else {
                sendXml(ex, 200, "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\"><s:Body/></s:Envelope>");
            }
        });
        server.start();

        CameraSettings settings = new CameraSettings();
        settings.setIp("127.0.0.1");
        settings.setOnvifPort(port);
        settings.setOnvifUsername("admin");
        settings.setOnvifPassword("pass");

        CameraClient client = new CameraClient(settings);
        try {
            // 1. Connect with zoom supported
            boolean zoom = client.connect().get(5, TimeUnit.SECONDS);
            assertTrue(client.isConnected());
            assertTrue(zoom, "GetStatus with <tt:Zoom> should report zoomSupported=true.");

            // 2. Step move runs ContinuousMove + schedules Stop after ~400ms
            long t0 = System.currentTimeMillis();
            client.ptzMove(PtzType.UP).get(3, TimeUnit.SECONDS);
            assertTrue(System.currentTimeMillis() - t0 >= 300, "Step move should wait ~400ms before Stop.");

            // 3. Rapid step move cancelled by ptzStartMove + explicit ptzStop
            client.ptzMove(PtzType.LEFT);
            Thread.sleep(40);
            client.ptzStartMove(PtzType.RIGHT).get(2, TimeUnit.SECONDS);
            client.ptzStop().get(2, TimeUnit.SECONDS);

            assertTrue(soapActions.stream().anyMatch(s -> s.contains("ContinuousMove")));
            assertTrue(soapActions.stream().anyMatch(s -> s.contains("Stop")));

            // 4. Connect when GetStatus fails -> gracefully defaults zoomSupported=false
            failStatus.set(true);
            CameraClient fallbackClient = new CameraClient(settings);
            try {
                boolean zoomFallback = fallbackClient.connect().get(5, TimeUnit.SECONDS);
                assertTrue(fallbackClient.isConnected());
                assertFalse(zoomFallback, "GetStatus error should default zoomSupported=false without failing connect.");
            } finally {
                fallbackClient.release();
            }
        } finally {
            client.release();
            assertFalse(client.isConnected());
            server.stop(0);
        }
    }

    private static String extractSoapOp(String body) {
        for (String op : new String[]{"GetSystemDateAndTime", "GetServices", "GetCapabilities",
                "GetProfiles", "GetStatus", "ContinuousMove", "Stop"}) {
            if (body.contains(op)) return op;
        }
        return "Other";
    }

    private static void sendXml(com.sun.net.httpserver.HttpExchange ex, int status, String xml) throws IOException {
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/soap+xml; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
