package io.panelassistant.android.dashboard;

import io.panelassistant.android.Config;
import static io.panelassistant.android.ConfigFakePreferencesKt.fakePreferences;
import static io.panelassistant.android.ConfigDashboardEntityKt.*;
import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import kotlinx.coroutines.Job;
import kotlinx.coroutines.JobKt;
import kotlinx.coroutines.sync.MutexKt;
import kotlinx.coroutines.test.TestCoroutineDispatchersKt;
import kotlinx.coroutines.test.TestCoroutineScheduler;
import kotlinx.coroutines.test.TestScopeKt;
import org.junit.Test;

/**
 * A card-read lookup scan through the real manager, OAuth refresh and /api/states against a local
 * Home Assistant stand-in: once the owner switches the filter off, the lookup sends no states request,
 * whether the switch lands before dispatch or while authentication refreshes the token. Adapted from
 * the integration review's probe (2026-12-10).
 */
public class UnknownReadLookupAuthWindowTest {
    static final String PATH = "/test-dashboard";

    @Test public void aLookupKeptOnFetchesStates() throws Exception { runAuthWindow("kept-on"); }
    @Test public void aLookupSwitchedOffBeforeDispatchSendsNothing() throws Exception { runAuthWindow("before-dispatch"); }
    @Test public void aLookupSwitchedOffDuringTokenRefreshSendsNoStatesRequest() throws Exception { runAuthWindow("during-auth"); }

    static void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void runAuthWindow(String timing) throws Exception {
        var server = new ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        CountDownLatch enteredAuth = new CountDownLatch(1);
        CountDownLatch releaseAuth = new CountDownLatch(1);
        CountDownLatch received = new CountDownLatch(1);
        try {
            String origin = "http://127.0.0.1:" + server.getLocalPort();
            Config config = new Config(fakePreferences(Map.ofEntries(
                Map.entry("ha_url", origin), Map.entry("ha_token", "expired"),
                Map.entry("ha_refresh_token", "fixture-refresh-" + timing),
                Map.entry("ha_token_expiry", 1L), Map.entry("ha_client_id", origin + "/"),
                Map.entry("home_dashboard", PATH), Map.entry("dashboard_entity_filter_enabled", true),
                Map.entry("dashboard_entity_filter_ids", "light.control"), Map.entry("dashboard_entity_learning", true),
                Map.entry("dashboard_entity_learning_applied", true), Map.entry("dashboard_entity_auto_runtime", true),
                Map.entry("dashboard_entity_auto_static", true)
            ), true, null).getInstance());
            prepareDashboardEntityInstance(config, origin, PATH, "existing-instance");
            var enabledAtRequest = new AtomicBoolean();
            var authenticated = new AtomicBoolean();
            Thread serving = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        var in = new BufferedInputStream(socket.getInputStream());
                        String requestLine = readLine(in);
                        String authorization = null;
                        int length = 0;
                        for (String header; !(header = readLine(in)).isEmpty(); ) {
                            String lower = header.toLowerCase(java.util.Locale.ROOT);
                            if (lower.startsWith("content-length:")) length = Integer.parseInt(header.substring(15).trim());
                            if (lower.startsWith("authorization:")) authorization = header.substring(14).trim();
                        }
                        in.readNBytes(length);
                        OutputStream out = socket.getOutputStream();
                        if (requestLine.contains(" /auth/token")) {
                            enteredAuth.countDown();
                            releaseAuth.await(5, TimeUnit.SECONDS);
                            byte[] body = "{\"access_token\":\"fresh-fixture-token\",\"expires_in\":1800}".getBytes(StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                            out.write(body);
                        } else {
                            if (requestLine.contains(" /api/states")) {
                                enabledAtRequest.set(getDashboardEntityFilterEnabled(config));
                                authenticated.set("Bearer fresh-fixture-token".equals(authorization));
                                received.countDown();
                            }
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                        }
                        out.flush();
                    } catch (IOException | InterruptedException ignored) {
                        // closed at the end of the case
                    }
                }
            });
            serving.setDaemon(true);
            serving.start();
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            EntityLearningManager manager = (EntityLearningManager) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafeField.get(null), EntityLearningManager.class);
            set(manager, "config", config);
            set(manager, "effectGeneration", new AtomicLong(9));
            set(manager, "initialized", true);
            set(manager, "periodicJob", JobKt.Job((Job)null));
            set(manager, "syncMutex", MutexKt.Mutex(false));
            var scheduler = new TestCoroutineScheduler();
            var scope = TestScopeKt.TestScope(TestCoroutineDispatchersKt.StandardTestDispatcher(scheduler, "auth-window-probe"));
            set(manager, "scope", scope.getBackgroundScope());
            check(manager.syncNow("unknown-entity-read"), "production manager admitted lookup");
            if (timing.equals("before-dispatch")) rawOff(config);
            scheduler.runCurrent();
            if (!timing.equals("before-dispatch")) {
                check(enteredAuth.await(5, TimeUnit.SECONDS), "real OAuth refresh did not start");
                check(received.getCount() == 1L, "states must start after authentication");
            }
            if (timing.equals("during-auth")) rawOff(config);
            releaseAuth.countDown();
            boolean sentStates = received.await(3, TimeUnit.SECONDS);
            var job = manager.getClass().getDeclaredField("syncJob");
            job.setAccessible(true);
            ((Job)job.get(manager)).cancel(null);
            if (timing.equals("kept-on")) check(sentStates && authenticated.get() && enabledAtRequest.get(), "positive control");
            else check(!sentStates, "lookup sent authenticated /api/states after the owner switched off filtering");
        } finally {
            releaseAuth.countDown();
            server.close();
        }
    }

    static String readLine(InputStream in) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != -1 && c != '\n'; ) if (c != '\r') line.write(c);
        return line.toString(StandardCharsets.UTF_8);
    }

    static void rawOff(Config config) {
        var update = EntityFilterProtocol.INSTANCE.parseUpdate("{\"enabled\":false}");
        check(update.getMode() == null && update.getEntityIds() == null, "select the no-mode A/B route branch");
        check(setDashboardEntityFilter(config, update.getEnabled(), getDashboardEntityFilterIds(config)), "production config setter");
        check(!getDashboardEntityFilterEnabled(config) && getDashboardEntityLearningApplied(config), "off with apply latch");
    }

}
