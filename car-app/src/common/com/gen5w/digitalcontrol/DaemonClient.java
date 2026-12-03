package com.gen5w.digitalcontrol;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import com.gen5w.digitalcontrol.edition.EditionConfig;
import com.gen5w.digitalcontrol.shared.ProtocolFrames;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * LocalSocket client communicating with the root ControlDaemon service.
 */
public final class DaemonClient {
    private static final ExecutorService LOG_EXEC = new ThreadPoolExecutor(
            0, 1, 15L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(64),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "digctl-client-log");
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private DaemonClient() {}

    public static final class CmdResult {
        public final boolean ok;
        public final String message;
        public final JSONObject values;

        public CmdResult(boolean ok, String message, JSONObject values) {
            this.ok = ok;
            this.message = message == null ? "" : message;
            this.values = values;
        }
    }

    public static JSONObject queryVehicleJson() {
        return queryVehicleJson(true);
    }

    public static JSONObject queryVehicleJsonPassive() {
        return queryVehicleJson(false);
    }

    private static JSONObject queryVehicleJson(boolean demand) {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "vehicle");
            req.put("demand", demand);
            return call(req, 2000);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static JSONObject queryDaemonInfo() {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "info");
            return call(req, 1500);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static CmdResult sendVehicleCommand(String action, String arg, String source) {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "cmd");
            req.put("action", action == null ? "" : action);
            req.put("arg", arg == null ? "" : arg);
            req.put("source", source == null ? "phone" : source);
            JSONObject resp = call(req, 9500);
            if (resp == null) {
                return new CmdResult(false, "ControlDaemon IPC not reachable", null);
            }
            return new CmdResult(
                    resp.optBoolean("ok", false),
                    resp.optString("message", ""),
                    resp.optJSONObject("values"));
        } catch (Throwable t) {
            return new CmdResult(false, "IPC error: " + t.getMessage(), null);
        }
    }

    public static void logClientEventAsync(final String tag, final String detail) {
        try {
            LOG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject req = new JSONObject();
                        req.put("op", "client_log");
                        req.put("tag", tag == null ? "APP" : tag);
                        req.put("detail", detail == null ? "" : detail);
                        call(req, 1200);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static CmdResult exportDiagnosticsNow() {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "export_diag");
            JSONObject resp = call(req, 24000);
            if (resp == null) {
                return new CmdResult(false, "ControlDaemon IPC not reachable", null);
            }
            return new CmdResult(
                    resp.optBoolean("ok", false),
                    resp.optString("message", ""),
                    null);
        } catch (Throwable t) {
            return new CmdResult(false, "Export IPC error: " + t.getMessage(), null);
        }
    }

    public static String fetchDiagnosticReport(int maxChars) {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "fetch_diag");
            req.put("maxChars", maxChars);
            JSONObject resp = call(req, 24000);
            if (resp == null || !resp.optBoolean("ok", false)) {
                return null;
            }
            return resp.optString("report", "");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JSONObject call(JSONObject req, int timeoutMs) throws Exception {
        LocalSocket sock = new LocalSocket();
        try {
            sock.connect(new LocalSocketAddress(
                    EditionConfig.IPC_SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT));
            sock.setSoTimeout(timeoutMs);
            ProtocolFrames.writeLineFrame(sock.getOutputStream(), req.toString());
            String line = ProtocolFrames.readLineFrame(sock.getInputStream());
            return line == null ? null : new JSONObject(line);
        } finally {
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
