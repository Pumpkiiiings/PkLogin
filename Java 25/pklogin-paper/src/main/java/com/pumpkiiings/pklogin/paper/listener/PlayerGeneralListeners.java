/*
 * The MIT License (MIT)
 *
 * Copyright © 2020 - 2026 - PkLogin Contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.pumpkiiings.pklogin.paper.listener;

import com.pumpkiiings.pklogin.paper.PkLoginPaper;
import com.pumpkiiings.pklogin.paper.task.LoginQueue;

import com.pumpkiiings.pklogin.common.manager.LoginManagement;
import lombok.RequiredArgsConstructor;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;

@RequiredArgsConstructor
public class PlayerGeneralListeners implements Listener {

    private final PkLoginPaper plugin;

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(PlayerQuitEvent e) {
        Player player = e.getPlayer();
        String name = player.getName();
        // Before cleanup, which is what forgets they were authenticated: only a
        // player who had actually logged in may leave a session behind.
        if (plugin.isAuthenticated(player)) {
            com.pumpkiiings.pklogin.common.manager.LoginSessions.remember(name, addressOf(player));
            com.pumpkiiings.pklogin.paper.manager.LimboManager.saveDisconnectLocation(plugin, player);
        }

        // A late quit from the replaced connection must not clear the new
        // connection's queue or authentication state.
        if (plugin.endConnection(player)) {
            LoginQueue.removeFromQueue(name);
            com.pumpkiiings.pklogin.paper.manager.PremiumManager.forget(name);
        }
        plugin.getProxyAuthCoordinator().forget(player);
        com.pumpkiiings.pklogin.paper.manager.LimboManager.discard(plugin, player);
        com.pumpkiiings.pklogin.paper.util.AdventureAPI.clearTitle(player);
    }

    /** @return the player's address, or null when the connection is already gone */
    private static String addressOf(Player player) {
        return player.getAddress() == null || player.getAddress().getAddress() == null
                ? null
                : player.getAddress().getAddress().getHostAddress();
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerCommandPreprocess(PlayerCommandPreprocessEvent e) {
        Player player = e.getPlayer();
        String name = player.getName();
        String message = e.getMessage().toLowerCase();
        String command = message.split(" ")[0];
        if (!plugin.isAuthenticated(player)) {
            // The premium question is answered by clicking, and those buttons run
            // /premium — which nobody has logged in to be allowed to use yet.
            boolean answeringQuestion = command.equals("/premium")
                    && com.pumpkiiings.pklogin.paper.manager.PremiumManager.isAwaitingAnswer(name);

            if (!answeringQuestion
                    && !command.equals("/login") && !command.equals("/register")
                    && !command.equals("/2fa") && !command.equals("/changepassword")) {
                e.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerMove(PlayerMoveEvent e) {
        if (e.isCancelled()) return;

        // PlayerTeleportEvent extends PlayerMoveEvent; allow plugin-initiated
        // teleports (such as moving the unauthenticated player to spawn.yml).
        if (e instanceof PlayerTeleportEvent) {
            PlayerTeleportEvent.TeleportCause cause = ((PlayerTeleportEvent) e).getCause();
            if (cause == PlayerTeleportEvent.TeleportCause.PLUGIN
                    || cause == PlayerTeleportEvent.TeleportCause.UNKNOWN) {
                return;
            }
        }

        Player player = e.getPlayer();
        String name = player.getName();
        if (plugin.isAuthenticated(player)) return;
        
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to != null && from.getY() > to.getY()) return;

        // Fix "too many packets" disconnect by using PlayerMoveEvent#setTo instead of Player#teleport
        e.setTo(from);
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onBlockPlace(BlockPlaceEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onBlockBreak(BlockBreakEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onEntityDamageEvent(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.SUICIDE) return;
        if (e.isCancelled()) return;
        if (!(e.getEntity() instanceof Player)) return;

        Player player = ((Player) e.getEntity());
        if (!plugin.isAuthenticated(player)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onAsyncPlayerChat(io.papermc.paper.event.player.AsyncChatEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler
    public void onInventoryOpen(InventoryOpenEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated((Player) e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent e) {
        String name = e.getWhoClicked().getName();
        if (!plugin.isAuthenticated((Player) e.getWhoClicked())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerDropItem(PlayerDropItemEvent e) {
        if (e.isCancelled()) return;

        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteract(PlayerInteractEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.SUICIDE) return;
        if (e.isCancelled()) return;

        if (e.getEntity() instanceof Player) {
            Player player = (Player) e.getEntity();
            if (!plugin.isAuthenticated(player)) {
                e.setCancelled(true);
                return;
            }
        }

        if (e.getDamager() instanceof Player) {
            Player player = (Player) e.getDamager();
            if (!plugin.isAuthenticated(player)) {
                e.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerShearEntity(PlayerShearEntityEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerFish(PlayerFishEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerBedEnter(PlayerBedEnterEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerEditBook(PlayerEditBookEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSignChange(SignChangeEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerItemHeld(PlayerItemHeldEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerItemConsume(PlayerItemConsumeEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerPickupItem(PlayerPickupItemEvent e) {
        String name = e.getPlayer().getName();
        if (!plugin.isAuthenticated(e.getPlayer())) e.setCancelled(true);
    }
}

