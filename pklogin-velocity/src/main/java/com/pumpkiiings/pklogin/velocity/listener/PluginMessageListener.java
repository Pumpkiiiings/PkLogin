package com.pumpkiiings.pklogin.velocity.listener;

import com.google.common.io.ByteArrayDataInput;
import com.google.common.io.ByteStreams;
import com.pumpkiiings.pklogin.velocity.PkLoginVelocity;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import java.util.List;
import java.util.Optional;
import java.util.Random;

public class PluginMessageListener {

    public static final MinecraftChannelIdentifier IDENTIFIER =
            MinecraftChannelIdentifier.from(com.pumpkiiings.pklogin.common.PluginConstants.CHANNEL_MAIN);

    private final PkLoginVelocity plugin;
    private final Random random = new Random();

    public PluginMessageListener(PkLoginVelocity plugin) {
        this.plugin = plugin;
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(IDENTIFIER)) {
            return;
        }

        // Never relayed: a backend's message is for the proxy to act on, and a
        // client's is a forgery attempt. This is what stops a player injecting
        // their own auto-login.
        event.setResult(PluginMessageEvent.ForwardResult.handled());

        if (!(event.getTarget() instanceof Player)) {
            return;
        }

        Player player = (Player) event.getTarget();
        ByteArrayDataInput in = ByteStreams.newDataInput(event.getData());
        final String subChannel;
        try {
            subChannel = in.readUTF();
        } catch (IllegalStateException malformed) {
            return;
        }

        if (com.pumpkiiings.pklogin.common.PluginConstants.SUBCHANNEL_VERIFY_REPLY.equals(subChannel)) {
            if (event.getSource() instanceof ServerConnection) {
                String serverName = ((ServerConnection) event.getSource()).getServerInfo().getName();
                plugin.getBackendVerification().handleReply(serverName, in);
            }
            return;
        }

        if (com.pumpkiiings.pklogin.common.PluginConstants.SUBCHANNEL_AUTH_STATE_REQUEST.equals(subChannel)) {
            handleAuthStateRequest(event, player, in);
            return;
        }

        if (com.pumpkiiings.pklogin.common.PluginConstants.SUBCHANNEL_AUTHENTICATED.equals(subChannel)) {
            boolean wasAuthenticated = plugin.isAuthenticated(player);
            // Player has successfully logged in or registered on the auth server
            if (!plugin.authenticate(player)) return;
            if (wasAuthenticated) return;
            
            com.pumpkiiings.pklogin.api.event.velocity.auth.VelocityPlayerAuthLoginEvent apiEvent = 
                new com.pumpkiiings.pklogin.api.event.velocity.auth.VelocityPlayerAuthLoginEvent(player);
            plugin.getServer().getEventManager().fire(apiEvent);
            
            handleAuthenticationSuccess(player);
        }
    }

    private void handleAuthStateRequest(PluginMessageEvent event, Player player, ByteArrayDataInput in) {
        if (!(event.getSource() instanceof ServerConnection)) return;
        ServerConnection source = (ServerConnection) event.getSource();

        // Only the backend this player is actually on may ask for their state.
        if (!player.getCurrentServer()
                .map(current -> current.getServerInfo().getName()
                        .equals(source.getServerInfo().getName()))
                .orElse(false)) return;

        final String username;
        final String uuid;
        final String requestNonce;
        try {
            username = in.readUTF();
            uuid = in.readUTF();
            requestNonce = in.readUTF();
        } catch (IllegalStateException malformed) {
            return;
        }

        if (!player.getUsername().equalsIgnoreCase(username)
                || !player.getUniqueId().toString().equals(uuid)
                || requestNonce.isEmpty()) return;

        // The connection's Mojang/Floodgate result belongs to the proxy. Make
        // that decision authoritative even if this request beats another event
        // listener that would normally populate the proxy session first.
        boolean authenticated = plugin.isAuthenticated(player)
                || player.isOnlineMode()
                || com.pumpkiiings.pklogin.common.hook.FloodgateHook
                        .isBedrockPlayer(player.getUniqueId());
        if (authenticated) plugin.authenticate(player);

        com.pumpkiiings.pklogin.velocity.ProxyAuthMessages.sendAuthState(
                plugin, player, requestNonce, authenticated);
    }

    private void handleAuthenticationSuccess(Player player) {
        if (!plugin.getBackendConfig().isAfterAuthEnabled()) {
            return;
        }

        List<String> servers = plugin.getBackendConfig().getAfterAuthServers();
        if (servers.isEmpty()) return;

        String targetServer = servers.get(random.nextInt(servers.size()));
        Optional<RegisteredServer> server = plugin.getServer().getServer(targetServer);

        if (server.isPresent()) {
            player.createConnectionRequest(server.get()).fireAndForget();
        } else {
            plugin.getLogger().warn("Target server {} not found for redirection after auth.", targetServer);
        }
    }
}
