package io.github.mohammadhadimohammadi2007_dot.lobby.server.display;

import io.github.mohammadhadimohammadi2007_dot.lobby.server.config.MessageKey;
import io.github.mohammadhadimohammadi2007_dot.lobby.server.placeholder.LobbyText;
import io.github.mohammadhadimohammadi2007_dot.lobby.server.vanish.Vanished;
import net.kyori.adventure.text.Component;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.packet.server.play.PlayerInfoUpdatePacket;
import net.minestom.server.network.packet.server.play.PlayerListHeaderAndFooterPacket;
import net.minestom.server.utils.PacketSendingUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

/**
 * The tab list: header and footer per player, every player's name with their rank, and, if wanted, only
 * the players of the viewer's own lobby instance. Vanished players are left out for viewers who may not see them,
 * and marked for those who may.
 *
 * <p>Names are the same for every viewer, so each is rendered once per refresh (once more for 1.8-1.12
 * clients), and only names that changed are sent: all of them in one packet per group of viewers.
 * Only used on the board thread.
 */
final class TabListService {

    /** One rendered name of a player in both client versions. */
    private record Name(Component modern, Component legacy) {
    }

    /** Viewers who get exactly the same names. */
    private record Group(boolean legacy) {
    }

    private final ClientTiers tiers;
    private final LobbyText text;
    private final io.github.mohammadhadimohammadi2007_dot.lobby.server.player.PermissionService permissions;
    private final BiPredicate<Player, Player> hidden;
    private final Map<UUID, Name> names = new HashMap<>();
    private final Set<UUID> knowNames = new HashSet<>();
    private final Map<UUID, Integer> listOrders = new HashMap<>();
    private final Set<UUID> knowOrders = new HashSet<>();
    private final Map<UUID, Component[]> headers = new HashMap<>();
    private final Map<UUID, Set<UUID>> unlisted = new HashMap<>();
    private int namePackets;

    /** @param hidden true if the viewer (first) must never see the target (second) listed: a vanished player */
    TabListService(ClientTiers tiers, LobbyText text,
                   io.github.mohammadhadimohammadi2007_dot.lobby.server.player.PermissionService permissions,
                   BiPredicate<Player, Player> hidden) {
        this.tiers = tiers;
        this.text = text;
        this.permissions = permissions;
        this.hidden = hidden;
    }

    /** Names, tab order and who is listed: every tab interval, for everybody at once, so updates go in one packet. */
    void refresh(TabConfig config, Collection<Player> online, TextCache cache) {
        if (!config.enabled()) {
            return;
        }
        names(config, online, cache);
        listOrder(config, online);
        listing(config.sameInstanceOnly(), online);
    }

    /** Header and footer: on every refresh, for the players whose turn it is ({@link Stagger}). */
    void headerAndFooter(TabConfig config, Collection<Player> online, TextCache cache, long previousTicks, long ticks) {
        if (!config.enabled()) {
            return;
        }
        for (Player viewer : online) {
            if (headers.containsKey(viewer.getUuid())
                    && !Stagger.due(previousTicks, ticks, config.intervalTicks(), viewer.getUuid())) {
                continue;
            }
            Component header = cache.render(config.header(), viewer);
            Component footer = cache.render(config.footer(), viewer);
            Component[] sent = headers.get(viewer.getUuid());
            if (sent == null || !sent[0].equals(header) || !sent[1].equals(footer)) {
                headers.put(viewer.getUuid(), new Component[]{header, footer});
                viewer.sendPacket(new PlayerListHeaderAndFooterPacket(header, footer));
            }
        }
    }

    private void names(TabConfig config, Collection<Player> online, TextCache cache) {
        List<Player> changed = new ArrayList<>();
        for (Player target : online) {
            Component modern = renderTabName(config.nameFormat().template(false), target, false, cache);
            Component legacy = renderTabName(config.nameFormat().template(true), target, true, cache);
            Name name = new Name(modern, legacy);
            if (Vanished.is(target)) {
                // Only viewers who may see vanished players have them listed, so everyone who sees this sees the mark.
                Component marker = text.message(MessageKey.VANISH_TAB_MARKER, (Player) null);
                name = new Name(marker.append(name.modern()), marker.append(name.legacy()));
            }
            if (!name.equals(names.put(target.getUuid(), name))) {
                changed.add(target);
            }
        }
        Map<Group, List<Player>> fresh = new LinkedHashMap<>();
        Map<Group, List<Player>> known = new LinkedHashMap<>();
        for (Player viewer : online) {
            Group group = new Group(tiers.legacyText(viewer));
            (knowNames.add(viewer.getUuid()) ? fresh : known).computeIfAbsent(group, ignored -> new ArrayList<>())
                    .add(viewer);
        }
        // Players who just joined get every name, the others only the ones that changed.
        fresh.forEach((group, viewers) -> sendNames(group, viewers, online));
        if (!changed.isEmpty()) {
            known.forEach((group, viewers) -> sendNames(group, viewers, changed));
        }
    }

    private Component renderTabName(String template, Player target, boolean legacy, TextCache cache) {
        if (template.isEmpty()) {
            return Component.empty();
        }
        String rawPrefix = permissions.meta(target).prefix();
        if (rawPrefix.isEmpty() || (!template.contains("<name>") && !template.contains("%player_name%"))) {
            return cache.about(template, target, legacy);
        }
        Component parsedPrefix = cache.about("%luckperms_prefix%", target, false);
        var nameColor = io.github.mohammadhadimohammadi2007_dot.lobby.server.placeholder.ComponentColors
                .lastColor(rawPrefix, parsedPrefix);
        if (nameColor == null && !template.contains("<name>")) {
            return cache.about(template, target, legacy);
        }
        Component coloredName = nameColor != null
                ? Component.text(target.getUsername(), nameColor)
                : Component.text(target.getUsername());
        String normalized = template.contains("%player_name%") ? template.replace("%player_name%", "<name>") : template;
        Component rendered = text.placeholders().render(normalized, target,
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component("name", coloredName));
        return legacy
                ? io.github.mohammadhadimohammadi2007_dot.lobby.server.chat.render.ComponentTransforms.downsampleColors(rendered)
                : rendered;
    }

    private void sendNames(Group group, List<Player> viewers, Collection<Player> targets) {
        List<PlayerInfoUpdatePacket.Entry> entries = new ArrayList<>(targets.size());
        for (Player target : targets) {
            Name name = names.get(target.getUuid());
            if (name == null) {
                // Joined (or left) while this refresh ran; the next refresh sends their name as a changed one.
                continue;
            }
            Component shown = group.legacy() ? name.legacy() : name.modern();
            entries.add(entry(target, true, shown));
        }
        if (entries.isEmpty()) {
            return;
        }
        PlayerInfoUpdatePacket packet = new PlayerInfoUpdatePacket(PlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME,
                entries);
        PacketSendingUtils.sendGroupedPacket(viewers, packet);
        namePackets++;
    }

    /** Hides the players of other instances from each viewer, or shows everyone again. */
    private void listing(boolean sameInstanceOnly, Collection<Player> online) {
        for (Player viewer : online) {
            Set<UUID> wanted = new HashSet<>();
            Instance own = viewer.getInstance();
            for (Player target : online) {
                if (target != viewer && ((sameInstanceOnly && !Objects.equals(target.getInstance(), own))
                        || hidden.test(viewer, target))) {
                    wanted.add(target.getUuid());
                }
            }
            Set<UUID> current = unlisted.getOrDefault(viewer.getUuid(), Set.of());
            if (wanted.equals(current)) {
                continue;
            }
            List<PlayerInfoUpdatePacket.Entry> entries = new ArrayList<>();
            for (Player target : online) {
                boolean hide = wanted.contains(target.getUuid());
                if (hide != current.contains(target.getUuid())) {
                    entries.add(entry(target, !hide, null));
                }
            }
            if (wanted.isEmpty()) {
                unlisted.remove(viewer.getUuid());
            } else {
                unlisted.put(viewer.getUuid(), wanted);
            }
            if (!entries.isEmpty()) {
                viewer.sendPacket(new PlayerInfoUpdatePacket(PlayerInfoUpdatePacket.Action.UPDATE_LISTED, entries));
            }
        }
    }

    /** Native 1.21.2+ tab list ordering: higher sortValue appears closer to the top of the tab list. */
    private void listOrder(TabConfig config, Collection<Player> online) {
        List<Player> changed = new ArrayList<>();
        for (Player target : online) {
            int order = Math.max(0, PlayerTeams.sortValue(permissions.meta(target), config.groupOrder()));
            if (!Integer.valueOf(order).equals(listOrders.put(target.getUuid(), order))) {
                changed.add(target);
            }
        }
        List<Player> fresh = new ArrayList<>();
        List<Player> known = new ArrayList<>();
        for (Player viewer : online) {
            (knowOrders.add(viewer.getUuid()) ? fresh : known).add(viewer);
        }
        if (!fresh.isEmpty()) {
            sendListOrders(fresh, online);
        }
        if (!changed.isEmpty() && !known.isEmpty()) {
            sendListOrders(known, changed);
        }
    }

    private void sendListOrders(List<Player> viewers, Collection<Player> targets) {
        List<PlayerInfoUpdatePacket.Entry> entries = new ArrayList<>(targets.size());
        for (Player target : targets) {
            Integer order = listOrders.get(target.getUuid());
            if (order == null) {
                continue;
            }
            entries.add(entry(target, true, null, order));
        }
        if (entries.isEmpty()) {
            return;
        }
        PlayerInfoUpdatePacket packet = new PlayerInfoUpdatePacket(PlayerInfoUpdatePacket.Action.UPDATE_LIST_ORDER,
                entries);
        PacketSendingUtils.sendGroupedPacket(viewers, packet);
    }

    /** An entry for one of the update actions; only the field of that action is sent. */
    private static PlayerInfoUpdatePacket.Entry entry(Player target, boolean listed, Component displayName) {
        return entry(target, listed, displayName, 0);
    }

    private static PlayerInfoUpdatePacket.Entry entry(Player target, boolean listed, Component displayName, int listOrder) {
        return new PlayerInfoUpdatePacket.Entry(target.getUuid(), target.getUsername(), List.of(), listed, 0,
                GameMode.SURVIVAL, displayName, null, listOrder, true);
    }

    /** Clears the header and footer of every player and forgets the names (the tab list was turned off). */
    void reset(Collection<Player> online) {
        for (Player viewer : online) {
            if (headers.remove(viewer.getUuid()) != null) {
                viewer.sendPacket(new PlayerListHeaderAndFooterPacket(Component.empty(), Component.empty()));
            }
        }
        listing(false, online);
        if (!names.isEmpty()) {
            List<PlayerInfoUpdatePacket.Entry> entries = online.stream().map(target -> entry(target, true, null)).toList();
            if (!entries.isEmpty()) {
                PacketSendingUtils.sendGroupedPacket(online,
                        new PlayerInfoUpdatePacket(PlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME, entries));
            }
        }
        if (!listOrders.isEmpty()) {
            List<PlayerInfoUpdatePacket.Entry> entries = online.stream().map(target -> entry(target, true, null, 0)).toList();
            if (!entries.isEmpty()) {
                PacketSendingUtils.sendGroupedPacket(online,
                        new PlayerInfoUpdatePacket(PlayerInfoUpdatePacket.Action.UPDATE_LIST_ORDER, entries));
            }
        }
        names.clear();
        knowNames.clear();
        listOrders.clear();
        knowOrders.clear();
    }

    void forget(UUID player) {
        names.remove(player);
        knowNames.remove(player);
        listOrders.remove(player);
        knowOrders.remove(player);
        headers.remove(player);
        unlisted.remove(player);
        unlisted.values().forEach(set -> set.remove(player));
    }

    /** How many name packets were sent, for tests and measurements. */
    int namePackets() {
        return namePackets;
    }
}
