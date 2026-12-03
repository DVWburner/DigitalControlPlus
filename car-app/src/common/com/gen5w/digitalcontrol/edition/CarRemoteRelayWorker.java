package com.gen5w.digitalcontrol.edition;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import com.gen5w.digitalcontrol.DaemonClient;
import com.gen5w.digitalcontrol.TrustVault;
import com.gen5w.digitalcontrol.shared.CryptoBox;
import com.gen5w.digitalcontrol.shared.RemoteEnvelope;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.URL;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Opportunistic HTTPS relay worker for user-configured self-hosted remote servers.
 *
 * Out of the box (when no server URL is configured), stays completely idle with zero network calls.
 * When the owner configures an HTTPS server URL, opportunistically polls for E2EE signed commands
 * whenever Wi-Fi, Bluetooth PAN, Ethernet, or USB internet is available.
 */
final class CarRemoteRelayWorker {
    private static final int CONNECT_TIMEOUT_MS = 4500;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_HTTP_BYTES = 262144;

    private final Context appContext;
    private final TrustVault vault;
    private final Runnable onStateChanged;
    private final Object wakeLock = new Object();

    private volatile boolean running = false;
    private volatile boolean lowPowerStandby = false;
    private volatile boolean systemShuttingDown = false;
    private volatile long lastSyncedTrustRevision = -1L;
    private volatile int authErrorState = RemoteEnvelope.AUTH_NONE;
    private volatile String statusSummary = "Disabled (Bluetooth-only — pair your phone to sync automatically)";
    private int consecutiveNetFailures = 0;
    private Boolean lastLoggedInternetRoute = null;

    CarRemoteRelayWorker(Context context, TrustVault vault, Runnable onStateChanged) {
        this.appContext = context.getApplicationContext();
        this.vault = vault;
        this.onStateChanged = onStateChanged;
    }

    private void fireStateChanged() {
        if (onStateChanged != null) {
            try {
                onStateChanged.run();
            } catch (Throwable ignored) {
            }
        }
    }

    void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "digctl-remote-relay");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
    }

    void notifyTrustUpdated() {
        lastSyncedTrustRevision = -1L;
        consecutiveNetFailures = 0;
        authErrorState = RemoteEnvelope.AUTH_NONE;
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
    }

    void notifyConnectivityChanged() {
        consecutiveNetFailures = 0;
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
    }

    String getStatusSummary() {
        return statusSummary;
    }

    int getAuthErrorState() {
        return authErrorState;
    }

    static EditionConfig.HealthCheckResult probeServerHealth(String baseUrl) {
        String norm = RemoteEnvelope.normalizeServerUrl(baseUrl);
        if (norm.isEmpty()) {
            return new EditionConfig.HealthCheckResult(false, false, "", "Empty URL");
        }
        try {
            HttpReply rep = getPublicJson(norm + "/api/v1/health", 6000);
            if (rep.code >= 200 && rep.code < 300 && rep.body != null) {
                boolean reqPw = RemoteEnvelope.parseHealthRequiresPassword(rep.body);
                String mode = reqPw ? "private" : "open";
                try {
                    JSONObject j = new JSONObject(rep.body);
                    mode = j.optString("accessMode", mode);
                } catch (Throwable ignored) {
                }
                return new EditionConfig.HealthCheckResult(true, reqPw, mode, "");
            }
            return new EditionConfig.HealthCheckResult(false, false, "", "HTTP " + rep.code);
        } catch (Throwable t) {
            return new EditionConfig.HealthCheckResult(false, false, "", t.getMessage());
        }
    }

    private void loop() {
        while (running) {
            long sleepMs = 6000L;
            try {
                if (!vault.isRemoteServerConfigured()) {
                    authErrorState = RemoteEnvelope.AUTH_NONE;
                    statusSummary = "Disabled (Bluetooth-only — syncs automatically from paired phone)";
                    sleepMs = 15000L;
                } else if (!vault.isPinConfigured()) {
                    statusSummary = "Idle — Set car PIN first";
                    sleepMs = 10000L;
                } else if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                    // Pause tight background retries on 401 so we never spam rate limits!
                    statusSummary = RemoteEnvelope.formatAuthStatusSummary(authErrorState);
                    sleepMs = 60000L;
                } else {
                    List<TrustVault.TrustedPhone> paired = vault.listTrustedPhones();
                    boolean hasRoute = hasCandidateInternetRoute();
                    if (lastLoggedInternetRoute == null || lastLoggedInternetRoute.booleanValue() != hasRoute) {
                        lastLoggedInternetRoute = Boolean.valueOf(hasRoute);
                        DaemonClient.logClientEventAsync("RELAY-NET", "hasCandidateInternetRoute=" + hasRoute);
                    }
                    if (paired.isEmpty()) {
                        statusSummary = "Idle — Pair a phone over BT first";
                        sleepMs = 10000L;
                    } else if (!hasRoute) {
                        statusSummary = "Offline — Waiting for Wi-Fi / BT Hotspot";
                        sleepMs = 12000L;
                    } else {
                        String baseUrl = vault.getRemoteServerUrl();
                        long curRev = vault.getTrustRevision();
                        if (curRev != lastSyncedTrustRevision) {
                            if (syncCarEnrollment(baseUrl, paired)) {
                                lastSyncedTrustRevision = curRev;
                            }
                        }
                        if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                            sleepMs = 60000L;
                        } else {
                            boolean pollOk = pollAndExecuteCommands(baseUrl, paired);
                            if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                                sleepMs = 60000L;
                            } else if (systemShuttingDown) {
                                sleepMs = 30000L;
                            } else if (pollOk) {
                                consecutiveNetFailures = 0;
                                sleepMs = lowPowerStandby ? 12000L : 3500L;
                            } else {
                                consecutiveNetFailures = Math.min(6, consecutiveNetFailures + 1);
                                sleepMs = Math.min(60000L, 4000L * (1L << Math.min(4, consecutiveNetFailures)));
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                consecutiveNetFailures = Math.min(6, consecutiveNetFailures + 1);
                statusSummary = "Relay waiting (" + t.getClass().getSimpleName() + ")";
                sleepMs = Math.min(60000L, 5000L * consecutiveNetFailures);
            }

            synchronized (wakeLock) {
                if (!running) break;
                try {
                    wakeLock.wait(sleepMs);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private boolean hasCandidateInternetRoute() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            if (ifs != null) {
                for (NetworkInterface nif : Collections.list(ifs)) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    String name = nif.getName();
                    if (name == null) continue;
                    if (name.startsWith("wlan")) {
                        // On Gen5W, wlan0 stays up as 192.168.0.1/24 (Wireless AA/CarPlay SoftAP) when Wi-Fi client is off.
                        // Only treat wlan* as an internet route when it holds an actual client IPv4 address.
                        boolean hasClientAddr = false;
                        Enumeration<java.net.InetAddress> addrs = nif.getInetAddresses();
                        while (addrs != null && addrs.hasMoreElements()) {
                            java.net.InetAddress ia = addrs.nextElement();
                            if (ia instanceof java.net.Inet4Address) {
                                String host = ia.getHostAddress();
                                if (host != null && !"192.168.0.1".equals(host) && !host.startsWith("169.254.")) {
                                    hasClientAddr = true;
                                    break;
                                }
                            }
                        }
                        if (hasClientAddr) {
                            return true;
                        }
                    } else if (name.startsWith("bnep") || name.startsWith("eth")
                            || name.startsWith("usb") || name.startsWith("rndis")
                            || name.startsWith("bt-pan") || name.startsWith("rmnet")) {
                        Enumeration<java.net.InetAddress> addrs = nif.getInetAddresses();
                        while (addrs != null && addrs.hasMoreElements()) {
                            java.net.InetAddress ia = addrs.nextElement();
                            if (ia instanceof java.net.Inet4Address) {
                                String host = ia.getHostAddress();
                                if (host != null && !host.startsWith("169.254.")) {
                                    return true;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni != null && ni.isConnected()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean syncCarEnrollment(String baseUrl, List<TrustVault.TrustedPhone> paired) {
        try {
            String carId = vault.getCarId();
            String carPubB64 = vault.getCarPublicKeySpkiB64();
            PrivateKey carPriv = vault.getCarPrivateKey();
            if (carId.isEmpty() || carPubB64.isEmpty() || carPriv == null) return false;

            long now = System.currentTimeMillis();
            String regCanonical = RemoteEnvelope.buildCarRegisterCanonical(carId, carPubB64, now);
            String carSig = CryptoBox.signEcdsaSha256B64(carPriv, regCanonical);

            JSONArray phonesArr = new JSONArray();
            for (TrustVault.TrustedPhone tp : paired) {
                JSONObject p = new JSONObject();
                p.put("phoneId", tp.phoneId);
                p.put("phoneName", tp.phoneName);
                p.put("platform", tp.platform);
                p.put("phonePublicKey", tp.publicKeySpkiB64);
                p.put("pairedAtMs", tp.pairedAtMs);
                p.put("carGrantSignature", tp.pairingGrantSigB64);
                phonesArr.put(p);
            }

            JSONObject body = new JSONObject();
            body.put("carId", carId);
            body.put("carPublicKey", carPubB64);
            body.put("timestampMs", now);
            body.put("carSignature", carSig);
            body.put("authorizedPhones", phonesArr);

            String pw = vault.getRemoteAccountToken();
            HttpReply rep = postJson(baseUrl + "/api/v1/cars/register", body, pw, 8000);
            if (rep.code == 401) {
                handleUnauthorizedResponse(rep.body, !pw.isEmpty());
                return false;
            }
            if (rep.code >= 200 && rep.code < 300) {
                if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                    authErrorState = RemoteEnvelope.AUTH_NONE;
                    fireStateChanged();
                }
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void handleUnauthorizedResponse(String respBody, boolean hasSavedPassword) {
        int classified = RemoteEnvelope.classifyUnauthorizedError(401, respBody, hasSavedPassword);
        authErrorState = classified;
        statusSummary = RemoteEnvelope.formatAuthStatusSummary(classified);
        fireStateChanged();
    }

    private boolean pollAndExecuteCommands(String baseUrl, List<TrustVault.TrustedPhone> paired) {
        try {
            String carId = vault.getCarId();
            PrivateKey carPriv = vault.getCarPrivateKey();
            if (carId.isEmpty() || carPriv == null) return false;

            long now = System.currentTimeMillis();
            String nonce = CryptoBox.randomHex(12);
            String canonical = RemoteEnvelope.buildCarPollCanonical(carId, now, nonce);
            String carSig = CryptoBox.signEcdsaSha256B64(carPriv, canonical);

            JSONObject pollBody = new JSONObject();
            pollBody.put("carId", carId);
            pollBody.put("timestampMs", now);
            pollBody.put("nonce", nonce);
            pollBody.put("waitSeconds", 12);
            pollBody.put("carSignature", carSig);

            JSONObject vehSnap = DaemonClient.queryVehicleJsonPassive();
            if (vehSnap != null && vehSnap.optBoolean("ok", false)) {
                JSONObject vals = vehSnap.optJSONObject("values");
                if (vals != null) {
                    int accSt = vals.optInt("power.acc_status", 0);
                    if (accSt == 7 || accSt == 255) {
                        if (!systemShuttingDown) {
                            DaemonClient.logClientEventAsync("RELAY-PAUSE", "Pausing relay poll: power.acc_status=" + accSt);
                        }
                        systemShuttingDown = true;
                        statusSummary = "Paused — Head unit entering low-power sleep";
                        return false;
                    }
                    systemShuttingDown = false;
                    boolean ignOn = "1".equals(vals.optString("power.ign", "0"));
                    boolean rdyOn = "1".equals(vals.optString("hv.ready", "0"));
                    boolean climOn = "1".equals(vals.optString("climate.on", "0"));
                    lowPowerStandby = (accSt != 0 && !ignOn && !rdyOn && !climOn);
                }
                String plainTelemetry = vehSnap.toString();
                JSONObject encryptedByPhone = new JSONObject();
                for (TrustVault.TrustedPhone tp : paired) {
                    try {
                        PublicKey pPub = CryptoBox.decodePublicKeySpkiB64(tp.publicKeySpkiB64);
                        CryptoBox.EncryptedBox tBox = CryptoBox.encryptToPublicKey(
                                pPub,
                                "telemetry|" + carId,
                                "GEN5W-TELEM-V1|" + carId + "|" + tp.phoneId,
                                plainTelemetry);
                        JSONObject bObj = new JSONObject();
                        bObj.put("ephemeralPubKey", tBox.ephemeralPubSpkiB64);
                        bObj.put("iv", tBox.ivB64);
                        bObj.put("ciphertext", tBox.ciphertextB64);
                        bObj.put("mac", tBox.macB64);
                        bObj.put("updatedAtMs", now);
                        encryptedByPhone.put(tp.phoneId, bObj);
                    } catch (Throwable ignored) {
                    }
                }
                pollBody.put("encryptedTelemetry", encryptedByPhone);
            }

            String pw = vault.getRemoteAccountToken();
            DaemonClient.logClientEventAsync("RELAY-POLL-BEGIN", "url=" + baseUrl + " waitSec=12 lowPowerStandby=" + lowPowerStandby);
            HttpReply rep = postJson(baseUrl + "/api/v1/car/poll", pollBody, pw, READ_TIMEOUT_MS);
            if (rep.code == 404) {
                // Server-side CAR_NOT_REGISTERED cleanup recovery: immediately re-register and retry poll!
                lastSyncedTrustRevision = -1L;
                long rev = vault.getTrustRevision();
                if (syncCarEnrollment(baseUrl, paired)) {
                    lastSyncedTrustRevision = rev;
                    long retryNow = System.currentTimeMillis();
                    String retryNonce = CryptoBox.randomHex(12);
                    String retrySig = CryptoBox.signEcdsaSha256B64(
                            carPriv, RemoteEnvelope.buildCarPollCanonical(carId, retryNow, retryNonce));
                    pollBody.put("timestampMs", retryNow);
                    pollBody.put("nonce", retryNonce);
                    pollBody.put("carSignature", retrySig);
                    rep = postJson(baseUrl + "/api/v1/car/poll", pollBody, vault.getRemoteAccountToken(), READ_TIMEOUT_MS);
                } else if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                    return false;
                }
            }
            if (rep.code == 401) {
                handleUnauthorizedResponse(rep.body, !pw.isEmpty());
                return false;
            }
            if (rep.code < 200 || rep.code >= 300 || rep.body == null) {
                statusSummary = "Server HTTP " + rep.code + " (" + baseUrl + ")";
                return false;
            }

            if (authErrorState != RemoteEnvelope.AUTH_NONE) {
                authErrorState = RemoteEnvelope.AUTH_NONE;
                fireStateChanged();
            }
            JSONObject resp = new JSONObject(rep.body);
            JSONArray commands = resp.optJSONArray("commands");
            int count = commands == null ? 0 : commands.length();
            statusSummary = "Connected to " + baseUrl.replace("https://", "") + " (queue: " + count + ")";
            DaemonClient.logClientEventAsync("RELAY-POLL-DONE", "http=" + rep.code + " cmds=" + count + " lowPowerStandby=" + lowPowerStandby);

            if (commands != null) {
                for (int i = 0; i < count; i++) {
                    JSONObject env = commands.optJSONObject(i);
                    if (env != null) {
                        processOneEnvelope(baseUrl, carId, carPriv, env);
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            statusSummary = "Waiting for internet (" + t.getClass().getSimpleName() + ")";
            return false;
        }
    }

    private void processOneEnvelope(String baseUrl, String carId, PrivateKey carPriv, JSONObject outer) {
        String commandId = outer.optString("commandId", "");
        String phoneId = outer.optString("phoneId", "");
        if (commandId.isEmpty()) return;

        if (vault.wasCommandExecuted(commandId)) {
            sendSignedAck(baseUrl, carId, carPriv, commandId, true, "Already executed (deduplicated)");
            return;
        }

        PublicKey phonePub = vault.getTrustedPhonePublicKey(phoneId);
        JSONObject inner;
        try {
            inner = RemoteEnvelope.verifyAndDecryptOnCar(
                    outer, carId, carPriv, phonePub, System.currentTimeMillis());
        } catch (Throwable secErr) {
            sendSignedAck(baseUrl, carId, carPriv, commandId, false, "Security rejected: " + secErr.getMessage());
            return;
        }

        String action = inner.optString("action", "").trim();
        String arg = inner.optString("arg", "");
        JSONObject themeObj = inner.optJSONObject("climateTheme");
        if ("apply_climate_theme".equals(action) && themeObj != null) {
            arg = themeObj.toString();
        }

        DaemonClient.CmdResult execRes = DaemonClient.sendVehicleCommand(action, arg, "remote");
        vault.recordExecutedCommand(commandId);
        vault.touchPhoneSeen(phoneId);
        statusSummary = (execRes.ok ? "Executed remote: " : "Refused remote: ") + execRes.message;
        sendSignedAck(baseUrl, carId, carPriv, commandId, execRes.ok, execRes.message);
    }

    private void sendSignedAck(
            String baseUrl,
            String carId,
            PrivateKey carPriv,
            String commandId,
            boolean ok,
            String resultMessage) {
        try {
            long now = System.currentTimeMillis();
            String msg = resultMessage == null ? "" : resultMessage;
            String msgHash = CryptoBox.sha256Hex(msg.getBytes(CryptoBox.UTF8));
            String canonical = RemoteEnvelope.buildCarAckCanonical(commandId, carId, ok, now, msgHash);
            String sig = CryptoBox.signEcdsaSha256B64(carPriv, canonical);

            JSONObject body = new JSONObject();
            body.put("commandId", commandId);
            body.put("carId", carId);
            body.put("ok", ok);
            body.put("status", ok ? "EXECUTED" : "FAILED");
            body.put("message", msg);
            body.put("executedAtMs", now);
            body.put("carSignature", sig);

            postJson(baseUrl + "/api/v1/car/ack", body, vault.getRemoteAccountToken(), 7000);
        } catch (Throwable ignored) {
        }
    }

    private static final class HttpReply {
        final int code;
        final String body;

        HttpReply(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpReply getPublicJson(String httpsUrl, int readTimeoutMs) throws Exception {
        if (httpsUrl == null || !httpsUrl.startsWith("https://")) {
            throw new SecurityException("Refusing non-HTTPS URL");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
        try {
            RemoteTlsHelper.configure(conn);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("GET");
            conn.setDoInput(true);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "DigitalControlPlus-Car/1.1.1");
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            return new HttpReply(code, readBoundedUtf8(is));
        } finally {
            conn.disconnect();
        }
    }

    private static HttpReply postJson(String httpsUrl, JSONObject payload, String bearerToken, int readTimeoutMs)
            throws Exception {
        if (httpsUrl == null || !httpsUrl.startsWith("https://")) {
            throw new SecurityException("Refusing non-HTTPS URL");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
        try {
            RemoteTlsHelper.configure(conn);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("POST");
            conn.setDoInput(true);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "DigitalControlPlus-Car/1.1.1");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }

            byte[] outBytes = payload.toString().getBytes(CryptoBox.UTF8);
            conn.setFixedLengthStreamingMode(outBytes.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(outBytes);
                os.flush();
            } finally {
                os.close();
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String respText = readBoundedUtf8(is);
            return new HttpReply(code, respText);
        } finally {
            conn.disconnect();
        }
    }

    private static String readBoundedUtf8(InputStream is) throws Exception {
        if (is == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > MAX_HTTP_BYTES) {
                    throw new SecurityException("HTTP response exceeded MAX_HTTP_BYTES");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), CryptoBox.UTF8);
        } finally {
            is.close();
        }
    }
}
