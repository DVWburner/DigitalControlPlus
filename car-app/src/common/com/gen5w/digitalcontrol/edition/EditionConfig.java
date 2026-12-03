package com.gen5w.digitalcontrol.edition;

import android.content.Context;

import com.gen5w.digitalcontrol.TrustVault;

/**
 * Unified build configuration: Bluetooth companion control + default community E2EE Remote Relay
 * (https://remote.ioniqthemes.com), easily customizable or switchable to any self-hosted server.
 */
public final class EditionConfig {
    public static final boolean REMOTE_ENABLED = true;
    public static final String EDITION_LABEL = "Bluetooth + Remote Server";
    public static final String IPC_SOCKET_NAME = "gen5w_digitalctl_pub";
    public static final String DEFAULT_REMOTE_URL = "https://remote.ioniqthemes.com";

    public static final class HealthCheckResult {
        public final boolean reachable;
        public final boolean requiresPassword;
        public final String accessMode;
        public final String error;

        public HealthCheckResult(boolean reachable, boolean requiresPassword, String accessMode, String error) {
            this.reachable = reachable;
            this.requiresPassword = requiresPassword;
            this.accessMode = accessMode == null ? "" : accessMode;
            this.error = error == null ? "" : error;
        }
    }

    public interface RemoteBridgeHandle {
        void notifyTrustUpdated();
        void notifyConnectivityChanged();
        String getStatusSummary();
        int getAuthErrorState();
        void stop();
    }

    private EditionConfig() {}

    public static HealthCheckResult probeServerHealth(String baseUrl) {
        return CarRemoteRelayWorker.probeServerHealth(baseUrl);
    }

    public static RemoteBridgeHandle startRemoteBridgeIfEnabled(Context context, TrustVault vault) {
        return startRemoteBridgeIfEnabled(context, vault, null);
    }

    public static RemoteBridgeHandle startRemoteBridgeIfEnabled(
            Context context,
            TrustVault vault,
            Runnable onStateChanged) {
        final CarRemoteRelayWorker worker = new CarRemoteRelayWorker(context, vault, onStateChanged);
        worker.start();
        return new RemoteBridgeHandle() {
            @Override
            public void notifyTrustUpdated() {
                worker.notifyTrustUpdated();
            }

            @Override
            public void notifyConnectivityChanged() {
                worker.notifyConnectivityChanged();
            }

            @Override
            public String getStatusSummary() {
                return worker.getStatusSummary();
            }

            @Override
            public int getAuthErrorState() {
                return worker.getAuthErrorState();
            }

            @Override
            public void stop() {
                worker.stop();
            }
        };
    }
}
