package ru.kuzya.duel;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;

/** Дуэли 1 на 1: у каждой пары своя копия арены, можно ставить коины или донат $. */
public final class KuzyaDuel extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private enum State { PREPARING, COUNTDOWN, ACTIVE, ENDING }

    private static final class Mode {
        String id, name, template, env;
        Material icon;
        final List<double[]> spawns = new ArrayList<>();
        List<String> kit = new ArrayList<>();
        boolean snowballs;
        double snowDamage;
    }

    private static final class Saved {
        ItemStack[] contents;
        Location loc;
        GameMode gm;
        double health;
        int food, level;
        float exp;
        boolean allowFlight;
    }

    private static final class Req {
        UUID from, to;
        Mode mode;
        long coins, cents;
        long at;
    }

    private static final class Duel {
        int id;
        UUID a, b;
        Mode mode;
        long coins, cents;
        State state = State.PREPARING;
        World world;
        Saved sa, sb;
        int left;      // секунд до конца боя
        int countdown;
    }

    /** Меню выбора режима и ставки. */
    private static final class Pick implements InventoryHolder {
        final UUID target;
        final String stage;
        Mode mode;
        Inventory inv;
        final List<String> keys = new ArrayList<>();

        Pick(UUID target, String stage) {
            this.target = target;
            this.stage = stage;
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private final Map<String, Mode> modes = new LinkedHashMap<>();
    private final Map<UUID, Req> requests = new HashMap<>();
    private final Map<UUID, Duel> byPlayer = new HashMap<>();
    private final Map<UUID, Mode> chosen = new HashMap<>();
    private final Map<UUID, UUID> chosenTarget = new HashMap<>();
    private final Map<UUID, Pick> customBet = new HashMap<>();
    private int nextId = 1;
    private File stateDir;
    private Eco eco;
    private boolean ecoTried;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        stateDir = new File(getDataFolder(), "state");
        stateDir.mkdirs();
        loadModes();
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("duel") != null) {
            getCommand("duel").setExecutor(this);
            getCommand("duel").setTabCompleter(this);
        }
        // чистим арены, оставшиеся после падения сервера
        File[] old = Bukkit.getWorldContainer().listFiles();
        if (old != null) {
            for (File f : old) {
                if (f.isDirectory() && f.getName().startsWith("duel_run_") && Bukkit.getWorld(f.getName()) == null) deleteAsync(f);
            }
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::refillSnow, 40L, 40L);
        getLogger().info("KuzyaDuel включён, режимов: " + modes.size());
    }

    @Override
    public void onDisable() {
        for (Duel d : new ArrayList<>(duels())) finish(d, null, "Сервер перезагружается — дуэль отменена.", true);
    }

    private List<Duel> duels() {
        List<Duel> l = new ArrayList<>();
        for (Duel d : byPlayer.values()) if (!l.contains(d)) l.add(d);
        return l;
    }

    private Eco eco() {
        if (eco == null && !ecoTried) {
            Plugin shop = Bukkit.getPluginManager().getPlugin("KuzyaShop");
            if (shop != null && shop.isEnabled()) {
                ecoTried = true;
                try {
                    eco = new Eco(shop);
                } catch (ReflectiveOperationException | RuntimeException ex) {
                    getLogger().warning("Не удалось подключить экономику KuzyaShop: " + ex.getMessage());
                }
            }
        }
        return eco;
    }

    // ---------- Режимы ----------

    private void loadModes() {
        modes.clear();
        ConfigurationSection s = getConfig().getConfigurationSection("modes");
        if (s == null) return;
        for (String id : s.getKeys(false)) {
            ConfigurationSection c = s.getConfigurationSection(id);
            if (c == null) continue;
            Mode m = new Mode();
            m.id = id;
            m.name = c.getString("name", id);
            m.template = c.getString("template", "duel_" + id + "_template");
            m.env = c.getString("environment", "NORMAL");
            Material ic = Material.matchMaterial(c.getString("icon", "IRON_SWORD"));
            m.icon = ic == null ? Material.IRON_SWORD : ic;
            m.kit = c.getStringList("kit");
            m.snowballs = c.getBoolean("snowballs", false);
            m.snowDamage = c.getDouble("snowball-damage", 2.0);
            for (int i = 1; i <= 2; i++) {
                if (c.contains("spawns." + i + ".x")) {
                    m.spawns.add(new double[] {c.getDouble("spawns." + i + ".x"), c.getDouble("spawns." + i + ".y"),
                        c.getDouble("spawns." + i + ".z"), c.getDouble("spawns." + i + ".yaw"), c.getDouble("spawns." + i + ".pitch")});
                }
            }
            modes.put(id, m);
        }
    }

    // ---------- Команда ----------

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (!(s instanceof Player p)) {
            s.sendMessage("Только для игроков.");
            return true;
        }
        if (a.length == 0) {
            p.sendMessage(T.m("&eИспользуй: &f/duel <ник> &7— вызвать на дуэль, &f/duel accept &7— принять."));
            return true;
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "accept": case "принять":
                accept(p);
                return true;
            case "deny": case "отклонить": {
                Req r = requests.remove(p.getUniqueId());
                if (r != null) {
                    Player f = Bukkit.getPlayer(r.from);
                    if (f != null) f.sendMessage(T.m("&c" + p.getName() + " отклонил дуэль."));
                }
                p.sendMessage(T.m("&7Вызов отклонён."));
                return true;
            }
            case "surrender": case "сдаться": {
                Duel d = byPlayer.get(p.getUniqueId());
                if (d == null || d.state != State.ACTIVE) {
                    p.sendMessage(T.m("&cТы сейчас не в бою."));
                    return true;
                }
                UUID other = d.a.equals(p.getUniqueId()) ? d.b : d.a;
                finish(d, other, p.getName() + " сдался.", false);
                return true;
            }
            case "setspawn":
                setSpawn(p, a);
                return true;
            case "reload":
                if (p.hasPermission("duel.admin")) {
                    reloadConfig();
                    loadModes();
                    p.sendMessage(T.m("&aКонфиг перечитан."));
                }
                return true;
            default:
                break;
        }
        Player t = Bukkit.getPlayerExact(a[0]);
        if (t == null) {
            p.sendMessage(T.m("&cИгрок не в сети."));
            return true;
        }
        if (t.equals(p)) {
            p.sendMessage(T.m("&cС собой драться нельзя."));
            return true;
        }
        if (byPlayer.containsKey(p.getUniqueId()) || byPlayer.containsKey(t.getUniqueId())) {
            p.sendMessage(T.m("&cКто-то из вас уже в дуэли."));
            return true;
        }
        if (modes.isEmpty()) {
            p.sendMessage(T.m("&cРежимы дуэли не настроены."));
            return true;
        }
        openModes(p, t);
        return true;
    }

    private void setSpawn(Player p, String[] a) {
        if (!p.hasPermission("duel.admin")) {
            p.sendMessage(T.m("&cНет прав."));
            return;
        }
        if (a.length < 3 || !(a[2].equals("1") || a[2].equals("2")) || !modes.containsKey(a[1])) {
            p.sendMessage(T.m("&eИспользуй: &f/duel setspawn <режим> <1|2> &7— встань на нужное место в мире-образце арены. Режимы: " + modes.keySet()));
            return;
        }
        Location l = p.getLocation();
        String base = "modes." + a[1] + ".spawns." + a[2];
        getConfig().set(base + ".x", l.getX());
        getConfig().set(base + ".y", l.getY());
        getConfig().set(base + ".z", l.getZ());
        getConfig().set(base + ".yaw", (double) l.getYaw());
        getConfig().set(base + ".pitch", (double) l.getPitch());
        saveConfig();
        loadModes();
        p.sendMessage(T.m("&aТочка " + a[2] + " режима &f" + a[1] + " &aсохранена."));
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            out.addAll(List.of("accept", "deny", "surrender"));
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
        } else if (a.length == 2 && a[0].equalsIgnoreCase("setspawn")) {
            out.addAll(modes.keySet());
        } else if (a.length == 3 && a[0].equalsIgnoreCase("setspawn")) {
            out.addAll(List.of("1", "2"));
        }
        return out;
    }

    // ---------- Меню ----------

    private ItemStack item(Material m, String name, String... lore) {
        ItemStack i = new ItemStack(m);
        ItemMeta mt = i.getItemMeta();
        mt.displayName(T.c(name));
        List<Component> l = new ArrayList<>();
        for (String x : lore) l.add(T.c(x));
        mt.lore(l);
        i.setItemMeta(mt);
        return i;
    }

    private void openModes(Player p, Player target) {
        Pick h = new Pick(target.getUniqueId(), "mode");
        Inventory inv = Bukkit.createInventory(h, 27, T.m("&8Дуэль с " + target.getName() + ": режим"));
        h.inv = inv;
        for (int i = 0; i < 27; i++) inv.setItem(i, item(Material.GRAY_STAINED_GLASS_PANE, " "));
        int slot = 10;
        for (Mode m : modes.values()) {
            if (slot > 16) break;
            h.keys.add(m.id);
            inv.setItem(slot++, item(m.icon, "&e" + m.name, m.snowballs ? "&7Снежки наносят урон." : "&7Выдаётся набор снаряжения.", "", "&eКлик — выбрать"));
        }
        p.openInventory(inv);
    }

    private void openBet(Player p, Player target, Mode m) {
        Pick h = new Pick(target.getUniqueId(), "bet");
        h.mode = m;
        Inventory inv = Bukkit.createInventory(h, 27, T.m("&8Ставка"));
        h.inv = inv;
        for (int i = 0; i < 27; i++) inv.setItem(i, item(Material.GRAY_STAINED_GLASS_PANE, " "));
        inv.setItem(9, item(Material.PAPER, "&aБез ставки", "&7Просто бой.", "", "&eКлик"));
        long[] coins = {1000, 10000, 100000};
        for (int i = 0; i < coins.length; i++) {
            h.keys.add("c" + coins[i]);
            inv.setItem(11 + i, item(Material.GOLD_NUGGET, "&6" + coins[i] + " коинов", "&7Победитель забирает обе ставки.", "", "&eКлик"));
        }
        long[] don = {50, 100, 500};
        for (int i = 0; i < don.length; i++) {
            h.keys.add("d" + don[i]);
            inv.setItem(15 + i, item(Material.EMERALD, "&a$" + String.format(Locale.US, "%.2f", don[i] / 100.0), "&7Донат-баланс. Победитель забирает обе ставки.", "", "&eКлик"));
        }
        inv.setItem(22, item(Material.NAME_TAG, "&eСвоя ставка", "&7Напиши в чат: число — коины,", "&7например &f5000&7, или &f$2.5 &7— доллары.", "", "&eКлик"));
        p.openInventory(inv);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Pick) e.setCancelled(true);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Pick h)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        int s = e.getRawSlot();
        Player t = Bukkit.getPlayer(h.target);
        if (t == null) {
            p.closeInventory();
            p.sendMessage(T.m("&cИгрок вышел."));
            return;
        }
        if (h.stage.equals("mode")) {
            int idx = s - 10;
            if (idx >= 0 && idx < h.keys.size()) openBet(p, t, modes.get(h.keys.get(idx)));
        } else {
            if (s == 9) {
                p.closeInventory();
                send(p, t, h.mode, 0, 0);
            } else if (s >= 11 && s <= 13) {
                long c = Long.parseLong(h.keys.get(s - 11).substring(1));
                p.closeInventory();
                send(p, t, h.mode, c, 0);
            } else if (s >= 15 && s <= 17) {
                long d = Long.parseLong(h.keys.get(3 + s - 15).substring(1));
                p.closeInventory();
                send(p, t, h.mode, 0, d);
            } else if (s == 22) {
                customBet.put(p.getUniqueId(), h);
                p.closeInventory();
                p.sendMessage(T.m("&6Напиши ставку: число — коины (&f5000&6) или &f$2.5 &6— доллары. Отмена: &cотмена"));
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(io.papermc.paper.event.player.AsyncChatEvent e) {
        Pick h = customBet.get(e.getPlayer().getUniqueId());
        if (h == null) return;
        e.setCancelled(true);
        final String text = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        final Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            customBet.remove(p.getUniqueId());
            if (text.equalsIgnoreCase("отмена")) {
                p.sendMessage(T.m("&7Отменено."));
                return;
            }
            Player t = Bukkit.getPlayer(h.target);
            if (t == null) {
                p.sendMessage(T.m("&cИгрок вышел."));
                return;
            }
            try {
                if (text.startsWith("$")) {
                    long c = Math.round(Double.parseDouble(text.substring(1).replace(',', '.')) * 100.0);
                    if (c <= 0) throw new NumberFormatException();
                    send(p, t, h.mode, 0, c);
                } else {
                    long c = Long.parseLong(text.replace(" ", ""));
                    if (c <= 0) throw new NumberFormatException();
                    send(p, t, h.mode, c, 0);
                }
            } catch (NumberFormatException ex) {
                p.sendMessage(T.m("&cНужно число. Попробуй ещё раз: /duel " + t.getName()));
            }
        });
    }

    // ---------- Вызов ----------

    private String betText(long coins, long cents) {
        if (coins > 0) return "&6" + coins + " коинов";
        if (cents > 0) return "&a$" + String.format(Locale.US, "%.2f", cents / 100.0);
        return "&7без ставки";
    }

    private boolean canPay(Player p, long coins, long cents) {
        if (coins <= 0 && cents <= 0) return true;
        Eco e = eco();
        if (e == null) return false;
        return e.coins(p.getUniqueId()) >= coins && e.donate(p.getUniqueId()) >= cents;
    }

    private void send(Player from, Player to, Mode m, long coins, long cents) {
        if (byPlayer.containsKey(from.getUniqueId()) || byPlayer.containsKey(to.getUniqueId())) {
            from.sendMessage(T.m("&cКто-то из вас уже в дуэли."));
            return;
        }
        if (!canPay(from, coins, cents)) {
            from.sendMessage(T.m("&cУ тебя недостаточно средств для такой ставки."));
            return;
        }
        Req r = new Req();
        r.from = from.getUniqueId();
        r.to = to.getUniqueId();
        r.mode = m;
        r.coins = coins;
        r.cents = cents;
        r.at = System.currentTimeMillis();
        requests.put(to.getUniqueId(), r);
        from.sendMessage(T.m("&aВызов отправлен игроку &f" + to.getName() + "&a. Режим: &f" + m.name + "&a, ставка: " + betText(coins, cents)));
        Component msg = T.m("&6&l⚔ &f" + from.getName() + " вызывает тебя на дуэль! Режим: &e" + m.name + "&f, ставка: " + betText(coins, cents) + " ")
                .append(T.m("&a&l[ПРИНЯТЬ]").clickEvent(ClickEvent.runCommand("/duel accept")))
                .append(T.m(" "))
                .append(T.m("&c&l[ОТКЛОНИТЬ]").clickEvent(ClickEvent.runCommand("/duel deny")));
        to.sendMessage(msg);
    }

    private void accept(Player p) {
        Req r = requests.remove(p.getUniqueId());
        if (r == null || System.currentTimeMillis() - r.at > 60_000L) {
            p.sendMessage(T.m("&cНет активных вызовов."));
            return;
        }
        Player f = Bukkit.getPlayer(r.from);
        if (f == null) {
            p.sendMessage(T.m("&cИгрок вышел."));
            return;
        }
        if (byPlayer.containsKey(p.getUniqueId()) || byPlayer.containsKey(f.getUniqueId())) {
            p.sendMessage(T.m("&cКто-то из вас уже в дуэли."));
            return;
        }
        if (!canPay(p, r.coins, r.cents) || !canPay(f, r.coins, r.cents)) {
            p.sendMessage(T.m("&cУ кого-то из вас не хватает средств на ставку."));
            f.sendMessage(T.m("&cУ кого-то из вас не хватает средств на ставку."));
            return;
        }
        if (r.mode.spawns.size() < 2) {
            p.sendMessage(T.m("&cАрена этого режима не настроена (нужны две точки появления)."));
            f.sendMessage(T.m("&cАрена этого режима не настроена."));
            return;
        }
        if (duels().size() >= getConfig().getInt("max-duels", 8)) {
            p.sendMessage(T.m("&cСейчас много дуэлей, попробуй чуть позже."));
            return;
        }
        start(f, p, r);
    }

    // ---------- Старт ----------

    private void start(Player a, Player b, Req r) {
        Duel d = new Duel();
        d.id = nextId++;
        d.a = a.getUniqueId();
        d.b = b.getUniqueId();
        d.mode = r.mode;
        d.coins = r.coins;
        d.cents = r.cents;
        d.left = getConfig().getInt("max-seconds", 300);
        byPlayer.put(d.a, d);
        byPlayer.put(d.b, d);
        if (!chargeBoth(d)) {
            byPlayer.remove(d.a);
            byPlayer.remove(d.b);
            a.sendMessage(T.m("&cНе удалось списать ставки. Дуэль отменена."));
            b.sendMessage(T.m("&cНе удалось списать ставки. Дуэль отменена."));
            return;
        }
        a.sendMessage(T.m("&eГотовлю арену..."));
        b.sendMessage(T.m("&eГотовлю арену..."));
        final String worldName = "duel_run_" + d.id + "_" + (System.currentTimeMillis() % 100000);
        final File src = new File(Bukkit.getWorldContainer(), d.mode.template);
        final File dst = new File(Bukkit.getWorldContainer(), worldName);
        World tw = Bukkit.getWorld(d.mode.template);
        if (tw != null) tw.save();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (!src.isDirectory()) throw new IOException("нет папки образца арены: " + src.getName());
                copyDir(src.toPath(), dst.toPath());
            } catch (IOException ex) {
                Bukkit.getScheduler().runTask(this, () -> abort(d, "Не удалось создать арену: " + ex.getMessage()));
                return;
            }
            Bukkit.getScheduler().runTask(this, () -> enter(d, worldName));
        });
    }

    /** Списывает ставки у обоих; если что-то не вышло — возвращает уже списанное. */
    private boolean chargeBoth(Duel d) {
        if (d.coins <= 0 && d.cents <= 0) return true;
        Eco e = eco();
        if (e == null) return false;
        List<Runnable> undo = new ArrayList<>();
        UUID[] ids = {d.a, d.b};
        for (UUID id : ids) {
            if (d.coins > 0) {
                if (!e.takeCoins(id, d.coins)) {
                    undo.forEach(Runnable::run);
                    return false;
                }
                final UUID u = id;
                undo.add(() -> e.addCoins(u, d.coins));
            }
            if (d.cents > 0) {
                if (!e.takeDonate(id, d.cents)) {
                    undo.forEach(Runnable::run);
                    return false;
                }
                final UUID u = id;
                undo.add(() -> e.addDonate(u, d.cents));
            }
        }
        return true;
    }

    private void abort(Duel d, String why) {
        if (d.state == State.ENDING) return;
        d.state = State.ENDING;
        Player a = Bukkit.getPlayer(d.a);
        Player b = Bukkit.getPlayer(d.b);
        refund(d);
        byPlayer.remove(d.a);
        byPlayer.remove(d.b);
        if (a != null) a.sendMessage(T.m("&c" + why + " Ставки возвращены."));
        if (b != null) b.sendMessage(T.m("&c" + why + " Ставки возвращены."));
    }

    private void refund(Duel d) {
        Eco e = eco();
        if (e == null) return;
        if (d.coins > 0) {
            e.addCoins(d.a, d.coins);
            e.addCoins(d.b, d.coins);
        }
        if (d.cents > 0) {
            e.addDonate(d.a, d.cents);
            e.addDonate(d.b, d.cents);
        }
    }

    private void enter(Duel d, String worldName) {
        if (d.state == State.ENDING) {
            deleteAsync(new File(Bukkit.getWorldContainer(), worldName));
            return;
        }
        Player a = Bukkit.getPlayer(d.a);
        Player b = Bukkit.getPlayer(d.b);
        if (a == null || b == null) {
            abort(d, "Игрок вышел до начала.");
            deleteAsync(new File(Bukkit.getWorldContainer(), worldName));
            return;
        }
        WorldCreator wc = new WorldCreator(worldName);
        try {
            wc.environment(World.Environment.valueOf(d.mode.env.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ignored) {
            // оставляем по умолчанию
        }
        World w = Bukkit.createWorld(wc);
        if (w == null) {
            abort(d, "Не удалось загрузить арену.");
            deleteAsync(new File(Bukkit.getWorldContainer(), worldName));
            return;
        }
        d.world = w;
        w.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        w.setGameRule(GameRule.DO_WEATHER_CYCLE, false);
        w.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        w.setGameRule(GameRule.ANNOUNCE_ADVANCEMENTS, false);
        w.setStorm(false);
        w.setPVP(true);
        d.sa = capture(a);
        d.sb = capture(b);
        saveState(d.a, d.sa);
        saveState(d.b, d.sb);
        double[] s1 = d.mode.spawns.get(0);
        double[] s2 = d.mode.spawns.get(1);
        prepare(a, d.mode);
        prepare(b, d.mode);
        a.teleport(new Location(w, s1[0], s1[1], s1[2], (float) s1[3], (float) s1[4]));
        b.teleport(new Location(w, s2[0], s2[1], s2[2], (float) s2[3], (float) s2[4]));
        d.state = State.COUNTDOWN;
        d.countdown = 5;
    }

    private Saved capture(Player p) {
        Saved s = new Saved();
        s.contents = p.getInventory().getContents().clone();
        s.loc = p.getLocation().clone();
        s.gm = p.getGameMode();
        s.health = p.getHealth();
        s.food = p.getFoodLevel();
        s.level = p.getLevel();
        s.exp = p.getExp();
        s.allowFlight = p.getAllowFlight();
        return s;
    }

    private void prepare(Player p, Mode m) {
        PlayerInventory inv = p.getInventory();
        inv.clear();
        inv.setArmorContents(new ItemStack[4]);
        inv.setItemInOffHand(null);
        p.setGameMode(GameMode.SURVIVAL);
        p.setAllowFlight(false);
        p.setFlying(false);
        for (PotionEffect ef : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(ef.getType());
        AttributeInstance at = p.getAttribute(Attribute.MAX_HEALTH);
        p.setHealth(at != null ? Math.min(at.getValue(), 20.0) : 20.0);
        p.setFoodLevel(20);
        p.setSaturation(20f);
        p.setFireTicks(0);
        p.setFallDistance(0f);
        for (String k : m.kit) {
            String[] sp = k.split(":");
            Material mat = Material.matchMaterial(sp[0].trim());
            if (mat == null) continue;
            int amt = 1;
            if (sp.length > 1) {
                try {
                    amt = Integer.parseInt(sp[1].trim());
                } catch (NumberFormatException ignored) {
                    amt = 1;
                }
            }
            ItemStack it = new ItemStack(mat, Math.max(1, amt));
            String n = mat.name();
            if (n.endsWith("_HELMET")) inv.setHelmet(it);
            else if (n.endsWith("_CHESTPLATE")) inv.setChestplate(it);
            else if (n.endsWith("_LEGGINGS")) inv.setLeggings(it);
            else if (n.endsWith("_BOOTS")) inv.setBoots(it);
            else inv.addItem(it);
        }
    }

    // ---------- Ход боя ----------

    private void tick() {
        for (Duel d : duels()) {
            Player a = Bukkit.getPlayer(d.a);
            Player b = Bukkit.getPlayer(d.b);
            if (d.state == State.COUNTDOWN) {
                if (a == null || b == null) continue;
                if (d.countdown > 0) {
                    Title t = Title.title(T.m("&e&l" + d.countdown), T.m("&7Режим: " + d.mode.name),
                            Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(800), Duration.ofMillis(100)));
                    a.showTitle(t);
                    b.showTitle(t);
                    a.playSound(a.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    b.playSound(b.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
                    d.countdown--;
                } else {
                    d.state = State.ACTIVE;
                    Title t = Title.title(T.m("&c&lБОЙ!"), T.m("&7Ставка: " + betText(d.coins, d.cents)));
                    a.showTitle(t);
                    b.showTitle(t);
                }
            } else if (d.state == State.ACTIVE) {
                d.left--;
                if (d.left <= 0) finish(d, null, "Время вышло — ничья, ставки возвращены.", false);
            }
        }
    }

    private void refillSnow() {
        for (Duel d : duels()) {
            if (d.state != State.ACTIVE || !d.mode.snowballs) continue;
            for (UUID id : new UUID[] {d.a, d.b}) {
                Player p = Bukkit.getPlayer(id);
                if (p == null) continue;
                int have = 0;
                for (ItemStack it : p.getInventory().getContents()) {
                    if (it != null && it.getType() == Material.SNOWBALL) have += it.getAmount();
                }
                if (have < 16) p.getInventory().addItem(new ItemStack(Material.SNOWBALL, Math.min(4, 16 - have)));
            }
        }
    }

    private Duel duelOf(Player p) {
        return byPlayer.get(p.getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Duel d = duelOf(p);
        if (d == null) return;
        if (d.state != State.ACTIVE) {
            e.setCancelled(true);
            return;
        }
        if (e.isCancelled()) return;
        if (p.getHealth() - e.getFinalDamage() <= 0.0) {
            e.setCancelled(true);
            UUID winner = d.a.equals(p.getUniqueId()) ? d.b : d.a;
            finish(d, winner, null, false);
        }
    }

    @EventHandler
    public void onSnow(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof Snowball sb) || !(e.getHitEntity() instanceof Player v)) return;
        if (!(sb.getShooter() instanceof Player s)) return;
        Duel d = duelOf(v);
        if (d == null || d != duelOf(s) || d.state != State.ACTIVE || !d.mode.snowballs || v.equals(s)) return;
        v.damage(d.mode.snowDamage, s);
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Duel d = duelOf(e.getPlayer());
        if (d == null || d.state == State.ACTIVE || d.state == State.ENDING) return;
        Location f = e.getFrom();
        Location t = e.getTo();
        if (t == null) return;
        if (f.getX() != t.getX() || f.getZ() != t.getZ() || f.getY() < t.getY() - 0.5) {
            Location n = f.clone();
            n.setYaw(t.getYaw());
            n.setPitch(t.getPitch());
            e.setTo(n);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFood(FoodLevelChangeEvent e) {
        if (e.getEntity() instanceof Player p && duelOf(p) != null) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (duelOf(e.getPlayer()) != null) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (duelOf(e.getPlayer()) != null) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (duelOf(e.getPlayer()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (duelOf(p) == null || p.hasPermission("duel.admin")) return;
        String l = e.getMessage().substring(1).split(" ")[0].toLowerCase(Locale.ROOT);
        if (l.equals("duel") || l.equals("msg") || l.equals("r") || l.equals("tell")) return;
        e.setCancelled(true);
        p.sendMessage(T.m("&cВо время дуэли команды отключены. Сдаться: &f/duel surrender"));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        requests.remove(p.getUniqueId());
        customBet.remove(p.getUniqueId());
        Duel d = duelOf(p);
        if (d == null) return;
        UUID other = d.a.equals(p.getUniqueId()) ? d.b : d.a;
        finish(d, other, p.getName() + " вышел с сервера.", false);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        final Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            File f = new File(stateDir, p.getUniqueId() + ".yml");
            if (f.exists() && duelOf(p) == null) {
                Saved s = loadState(f);
                if (s != null) restore(p, s);
                f.delete();
                p.sendMessage(T.m("&eТвои вещи и позиция после прерванной дуэли восстановлены."));
            }
        }, 20L);
    }

    // ---------- Финал ----------

    private void finish(Duel d, UUID winner, String reason, boolean shutdown) {
        if (d.state == State.ENDING) return;
        boolean wasPreparing = d.state == State.PREPARING;
        d.state = State.ENDING;
        Player a = Bukkit.getPlayer(d.a);
        Player b = Bukkit.getPlayer(d.b);
        Eco e = eco();
        String res;
        if (winner == null) {
            refund(d);
            res = reason != null ? reason : "Ничья.";
        } else {
            Player w = Bukkit.getPlayer(winner);
            String wn = w != null ? w.getName() : Bukkit.getOfflinePlayer(winner).getName();
            if (e != null) {
                if (d.coins > 0) e.addCoins(winner, d.coins * 2);
                if (d.cents > 0) e.addDonate(winner, d.cents * 2);
            }
            res = "Победил &a" + wn + "&f!" + (reason != null ? " &7(" + reason + ")" : "")
                    + (d.coins > 0 || d.cents > 0 ? " &fПриз: " + betText(d.coins * 2, d.cents * 2) : "");
        }
        for (Player p : new Player[] {a, b}) {
            if (p == null) continue;
            Saved s = p.getUniqueId().equals(d.a) ? d.sa : d.sb;
            if (s != null) restore(p, s);
            new File(stateDir, p.getUniqueId() + ".yml").delete();
            if (!wasPreparing) p.sendMessage(T.m("&6&l⚔ &fДуэль окончена. " + res));
        }
        byPlayer.remove(d.a);
        byPlayer.remove(d.b);
        final World w = d.world;
        if (w != null) {
            Runnable cleanup = () -> {
                File dir = w.getWorldFolder();
                for (Player pl : new ArrayList<>(w.getPlayers())) {
                    pl.teleport(Bukkit.getWorlds().get(0).getSpawnLocation());
                }
                Bukkit.unloadWorld(w, false);
                deleteAsync(dir);
            };
            if (shutdown) cleanup.run();
            else Bukkit.getScheduler().runTaskLater(this, cleanup, 20L);
        }
    }

    private void restore(Player p, Saved s) {
        p.getInventory().clear();
        p.getInventory().setContents(s.contents);
        p.setGameMode(s.gm);
        p.setAllowFlight(s.allowFlight || s.gm == GameMode.CREATIVE || s.gm == GameMode.SPECTATOR);
        p.setHealth(Math.max(1.0, Math.min(s.health, p.getAttribute(Attribute.MAX_HEALTH) != null ? p.getAttribute(Attribute.MAX_HEALTH).getValue() : 20.0)));
        p.setFoodLevel(s.food);
        p.setLevel(s.level);
        p.setExp(s.exp);
        for (PotionEffect ef : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(ef.getType());
        p.setFireTicks(0);
        p.setFallDistance(0f);
        if (s.loc != null && s.loc.getWorld() != null) p.teleport(s.loc);
    }

    // ---------- Сохранение состояния на диск ----------

    private void saveState(UUID id, Saved s) {
        YamlConfiguration y = new YamlConfiguration();
        ItemStack[] c = s.contents.clone();
        for (int i = 0; i < c.length; i++) if (c[i] == null) c[i] = new ItemStack(Material.AIR);
        y.set("items", Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(Arrays.asList(c))));
        y.set("world", s.loc.getWorld().getName());
        y.set("x", s.loc.getX());
        y.set("y", s.loc.getY());
        y.set("z", s.loc.getZ());
        y.set("yaw", (double) s.loc.getYaw());
        y.set("pitch", (double) s.loc.getPitch());
        y.set("gm", s.gm.name());
        y.set("health", s.health);
        y.set("food", s.food);
        y.set("level", s.level);
        y.set("exp", (double) s.exp);
        y.set("fly", s.allowFlight);
        try {
            y.save(new File(stateDir, id + ".yml"));
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить состояние игрока: " + ex.getMessage());
        }
    }

    private Saved loadState(File f) {
        try {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
            Saved s = new Saved();
            s.contents = ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(y.getString("items", "")));
            World w = Bukkit.getWorld(y.getString("world", "world"));
            s.loc = w == null ? Bukkit.getWorlds().get(0).getSpawnLocation()
                    : new Location(w, y.getDouble("x"), y.getDouble("y"), y.getDouble("z"), (float) y.getDouble("yaw"), (float) y.getDouble("pitch"));
            s.gm = GameMode.valueOf(y.getString("gm", "SURVIVAL"));
            s.health = y.getDouble("health", 20.0);
            s.food = y.getInt("food", 20);
            s.level = y.getInt("level");
            s.exp = (float) y.getDouble("exp");
            s.allowFlight = y.getBoolean("fly");
            return s;
        } catch (RuntimeException ex) {
            getLogger().severe("Не удалось прочитать состояние " + f.getName() + ": " + ex.getMessage());
            return null;
        }
    }

    // ---------- Файлы ----------

    private static void copyDir(Path src, Path dst) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String n = file.getFileName().toString();
                if (n.equals("session.lock") || n.equals("uid.dat")) return FileVisitResult.CONTINUE;
                Files.copy(file, dst.resolve(src.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void deleteAsync(File dir) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (!dir.exists()) return;
                Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                        Files.deleteIfExists(d);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ex) {
                getLogger().warning("Не удалось удалить арену " + dir.getName() + ": " + ex.getMessage());
            }
        });
    }
}
