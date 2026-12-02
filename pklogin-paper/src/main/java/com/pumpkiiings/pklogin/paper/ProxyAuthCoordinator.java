/*
 * The MIT License (MIT)
 *
 * Copyright © 2020 - 2026 - PkLogin Contributors
 */
package com.pumpkiiings.pklogin.paper;

import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.pumpkiiings.pklogin.common.PluginConstants;
import com.pumpkiiings.pklogin.common.security.ProxyMessageSecurity;
import com.pumpkiiings.pklogin.paper.listener.PlayerJoinListeners;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerRegisterChannelEvent;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Waits for Velocity's connection decision before the backend displays auth UI. */
public final class ProxyAuthCoordinator implements Listener {

    private static final long RETRY_DELAY_TICKS = 10L;
    private static final long RESPONSE_TIMEOUT_TICKS = 40L;

    private static final class Pending {
        private final Player player;
        private final String nonce;

        private Pending(Player player, String nonce) {
            this.player = player;
            this.nonce = nonce;
        }
    }

    private final PkLoginPaper plugin;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Player> pendingAuthenticatedNotifications = new ConcurrentHashMap<>();

    public ProxyAuthCoordinator(PkLoginPaper plugin) {
        this.plugin = plugin;
    }

    public void request(Player player) {
        String requestNonce = ProxyMessageSecurity.newNonce();
        Pending request = new Pending(player, requestNonce);
        pending.put(key(player.getName()), request);

        // Retry once in case the initial request raced Velocity's server-switch
        // state transition on the proxy.
        player.getScheduler().runDelayed(plugin, task -> {
            Pending current = pending.get(key(player.getName()));
            if (current != request || !player.isOnline() || plugin.isAuthenticated(player)) return;
            if (player.getListeningPluginChannels().contains(PluginConstants.CHANNEL_MAIN)) {
                sendRequest(player, request.nonce);
            }
        }, null, RETRY_DELAY_TICKS);

        player.getScheduler().runDelayed(plugin, task -> {
            if (!pending.remove(key(player.getName()), request)) return;
            if (!player.isOnline() || plugin.isAuthenticated(player)) return;

            plugin.getLogger().warning("Velocity did not answer the auth-state request for "
                    + player.getName() + "; falling back to backend authentication.");
            PlayerJoinListeners.beginPasswordAuthentication(plugin, player, true);
        }, () -> pending.remove(key(player.getName()), request), RESPONSE_TIMEOUT_TICKS);

        // CraftPlayer silently drops plugin messages sent before the client/proxy
        // registers the channel via minecraft:register (often after PlayerJoinEvent).
        if (player.getListeningPluginChannels().contains(PluginConstants.CHANNEL_MAIN)) {
            sendRequest(player, requestNonce);
        }
    }

    /** Sends SUBCHANNEL_AUTHENTICATED once the player's plugin channel is registered. */
    public void notifyAuthenticated(Player player) {
        player.getScheduler().run(plugin, task -> {
            if (!player.isOnline() || !plugin.isAuthenticated(player)) return;
            if (player.getListeningPluginChannels().contains(PluginConstants.CHANNEL_MAIN)) {
                sendAuthenticated(player);
            } else {
                pendingAuthenticatedNotifications.put(key(player.getName()), player);
            }
        }, null);
    }

    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event) {
        if (!PluginConstants.CHANNEL_MAIN.equals(event.getChannel())) return;

        Player player = event.getPlayer();
        String key = key(player.getName());

        Pending request = pending.get(key);
        if (request != null && request.player == player && !plugin.isAuthenticated(player)) {
            sendRequest(player, request.nonce);
        }

        Player pendingAuth = pendingAuthenticatedNotifications.get(key);
        if (pendingAuth == player && pendingAuthenticatedNotifications.remove(key, player)
                && plugin.isAuthenticated(player)) {
            sendAuthenticated(player);
        }
    }

    private void sendRequest(Player player, String requestNonce) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF(PluginConstants.SUBCHANNEL_AUTH_STATE_REQUEST);
        out.writeUTF(player.getName());
        out.writeUTF(player.getUniqueId().toString());
        out.writeUTF(requestNonce);
        try {
            player.sendPluginMessage(plugin, PluginConstants.CHANNEL_MAIN, out.toByteArray());
        } catch (RuntimeException sendFailure) {
            plugin.getLogger().warning("Could not request auth state from Velocity for "
                    + player.getName() + ": " + sendFailure.getMessage());
        }
    }

    private void sendAuthenticated(Player player) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF(PluginConstants.SUBCHANNEL_AUTHENTICATED);
        try {
            player.sendPluginMessage(plugin, PluginConstants.CHANNEL_MAIN, out.toByteArray());
        } catch (RuntimeException sendFailure) {
            plugin.getLogger().warning("Could not notify Velocity of authentication for "
                    + player.getName() + ": " + sendFailure.getMessage());
        }
    }

    /** Consumes the response only when it belongs to this exact connection and request. */
    public boolean accept(Player player, String requestNonce) {
        String key = key(player.getName());
        Pending request = pending.get(key);
        if (request == null || request.player != player
                || !ProxyMessageSecurity.constantTimeEquals(request.nonce, requestNonce)) {
            return false;
        }
        return pending.remove(key, request);
    }

    public void forget(Player player) {
        String key = key(player.getName());
        Pending request = pending.get(key);
        if (request != null && request.player == player) pending.remove(key, request);
        pendingAuthenticatedNotifications.remove(key, player);
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
