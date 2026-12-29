package de.funsmp.funhomes;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class FunHomes extends JavaPlugin implements Listener, TabCompleter {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private final Map<UUID, Map<String, Home>> cache = new ConcurrentHashMap<>();
    private final Map<UUID, PendingTeleport> pending = new ConcurrentHashMap<>();
    private final Map<UUID, String> renamePrompts = new ConcurrentHashMap<>();
    private final ExecutorService databaseExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FunHomes-SQLite"); t.setDaemon(true); return t;
    });
    private Connection connection;
    private FileConfiguration cfg, msg;

    @Override public void onEnable() {
        saveDefaultConfig();
        saveResource("messages.yml", false);
        cfg = getConfig();
        msg = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(new File(getDataFolder(), "messages.yml"));
        try {
            Class.forName("de.funsmp.funhomes.libs.sqlite.JDBC");
            connection = DriverManager.getConnection("jdbc:sqlite:" + new File(getDataFolder(), "homes.db").getAbsolutePath());
            try (Statement s = connection.createStatement()) {
                s.executeUpdate("PRAGMA journal_mode=WAL");
                s.executeUpdate("PRAGMA foreign_keys=ON");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS homes (owner TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, world TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, yaw REAL NOT NULL, pitch REAL NOT NULL, public INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner,name))");
            }
        } catch (Exception ex) { getLogger().severe("Could not initialize SQLite: " + ex.getMessage()); getServer().getPluginManager().disablePlugin(this); return; }
        for (String command : List.of("sethome","home","homes","delhome","renamehome")) {
            PluginCommand c = getCommand(command);
            if (c != null) { c.setExecutor(this::executeCommand); c.setTabCompleter(this); }
        }
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("FunHomes enabled.");
    }

    @Override public void onDisable() {
        pending.values().forEach(PendingTeleport::cancel);
        databaseExecutor.shutdown();
        try { if (!databaseExecutor.awaitTermination(3, TimeUnit.SECONDS)) databaseExecutor.shutdownNow(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { if (connection != null && !connection.isClosed()) connection.close(); } catch (SQLException ignored) {}
    }

    private boolean executeCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        if (cmd.equals("home") && args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("funhomes.admin.reload")) { tell(sender,"no-permission"); return true; }
            reloadConfig(); cfg=getConfig(); msg=org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(new File(getDataFolder(),"messages.yml"));
            tell(sender,"reloaded"); return true;
        }
        if (!(sender instanceof Player p)) { tell(sender,"players-only"); return true; }
        switch (cmd) {
            case "sethome" -> {
                if (!p.hasPermission("funhomes.sethome")) { tell(p,"no-permission"); break; }
                String name = normalize(args.length == 0 ? "default" : args[0]);
                if (!validName(name)) { tell(p,"invalid-name"); break; }
                if (!worldAllowed(p.getWorld().getName())) { tell(p,"world-denied"); break; }
                loadHomes(p.getUniqueId(), homes -> {
                    int limit = limit(p);
                    if (!homes.containsKey(name) && homes.size() >= limit) { tell(p,"limit", "limit", String.valueOf(limit)); return; }
                    Home h = new Home(p.getUniqueId(),name,p.getWorld().getName(),p.getLocation().getX(),p.getLocation().getY(),p.getLocation().getZ(),p.getLocation().getYaw(),p.getLocation().getPitch(),false);
                    saveHome(h, ok -> { if(ok) { homes.put(name,h); tell(p,"set","name",name); } else tell(p,"database-error"); });
                });
            }
            case "home" -> {
                if (!p.hasPermission("funhomes.use")) { tell(p,"no-permission"); break; }
                if (args.length == 0) teleportHome(p,p.getUniqueId(),"default");
                else if (args.length == 1 && args[0].contains(":")) visit(p,args[0]);
                else if (args.length == 1) teleportHome(p,p.getUniqueId(),normalize(args[0]));
                else tell(p,"usage-home");
            }
            case "homes" -> { if (!p.hasPermission("funhomes.use")) tell(p,"no-permission"); else openHomes(p,0); }
            case "delhome" -> {
                if (!p.hasPermission("funhomes.delete")) { tell(p,"no-permission"); break; }
                if (args.length != 1) { tell(p,"usage-delete"); break; }
                String name=normalize(args[0]);
                databaseExecutor.execute(() -> { boolean ok=delete(p.getUniqueId(),name); Bukkit.getScheduler().runTask(this,()->{ if(ok){ cache.computeIfAbsent(p.getUniqueId(),k->new ConcurrentHashMap<>()).remove(name); tell(p,"deleted","name",name);} else tell(p,"not-found"); }); });
            }
            case "renamehome" -> {
                if (!p.hasPermission("funhomes.delete")) { tell(p,"no-permission"); break; }
                if (args.length != 2 || !validName(normalize(args[1]))) { tell(p,"usage-rename"); break; }
                rename(p,normalize(args[0]),normalize(args[1]));
            }
        }
        return true;
    }

    private void rename(Player p,String oldName,String newName) {
        databaseExecutor.execute(() -> {
            boolean ok=false;
            try(PreparedStatement q=connection.prepareStatement("UPDATE homes SET name=? WHERE owner=? AND name=? AND NOT EXISTS(SELECT 1 FROM homes WHERE owner=? AND name=?)")) {
                q.setString(1,newName); q.setString(2,p.getUniqueId().toString()); q.setString(3,oldName); q.setString(4,p.getUniqueId().toString()); q.setString(5,newName); ok=q.executeUpdate()>0;
            } catch(SQLException e){getLogger().warning("Rename failed: "+e.getMessage());}
            boolean result=ok; Bukkit.getScheduler().runTask(this,()->{ if(result){ Map<String,Home> m=cache.get(p.getUniqueId()); if(m!=null){Home h=m.remove(oldName); if(h!=null)m.put(newName,new Home(h.owner,newName,h.world,h.x,h.y,h.z,h.yaw,h.pitch,h.isPublic));} tell(p,"renamed","old",oldName,"new",newName); openHomes(p,0);} else tell(p,"rename-failed"); });
        });
    }

    private void visit(Player p,String argument) {
        String[] parts=argument.split(":",2); if(parts.length!=2 || !p.hasPermission("funhomes.visit")){tell(p,"no-permission");return;}
        OfflinePlayer target=Bukkit.getOfflinePlayer(parts[0]);
        if(target.getUniqueId()==null){tell(p,"not-found");return;}
        String name=normalize(parts[1]);
        databaseExecutor.execute(()->{
            Home h=getHome(target.getUniqueId(),name);
            Bukkit.getScheduler().runTask(this,()->{
                if(h==null || !h.isPublic){tell(p,"not-shared");return;}
                beginTeleport(p,h);
            });
        });
    }

    private void teleportHome(Player p,UUID owner,String name) {
        loadHomes(owner, homes -> { Home h=homes.get(name); if(h==null){tell(p,"not-found");return;} beginTeleport(p,h); });
    }

    private void beginTeleport(Player p,Home h) {
        World w=Bukkit.getWorld(h.world);
        if(w==null){tell(p,"world-unavailable");return;}
        Location destination=new Location(w,h.x,h.y,h.z,h.yaw,h.pitch);
        int delay=Math.max(0,cfg.getInt("teleport.delay-seconds",3));
        long now=System.currentTimeMillis(), cooldown=cfg.getLong("teleport.cooldown-seconds",5)*1000L;
        PendingTeleport previous=pending.get(p.getUniqueId());
        if(previous!=null){tell(p,"already-teleporting");return;}
        long last=lastTeleport.getOrDefault(p.getUniqueId(),0L);
        if(now-last<cooldown){tell(p,"cooldown","seconds",String.valueOf((cooldown-(now-last)+999)/1000));return;}
        if(delay==0){finishTeleport(p,destination);return;}
        PendingTeleport task=new PendingTeleport(p,destination,p.getLocation().clone(),cfg.getBoolean("teleport.cancel-on-move",true),cfg.getBoolean("teleport.cancel-on-damage",true));
        pending.put(p.getUniqueId(),task);
        task.runTaskTimer(this,0L,20L);
    }
    private final Map<UUID,Long> lastTeleport=new ConcurrentHashMap<>();
    private void finishTeleport(Player p,Location to) {
        if(!p.isOnline())return;
        pending.remove(p.getUniqueId());
        p.teleport(to); lastTeleport.put(p.getUniqueId(),System.currentTimeMillis());
        if(cfg.getBoolean("sounds.enabled",true))p.playSound(p.getLocation(),Sound.ENTITY_ENDERMAN_TELEPORT,1f,1f); tell(p,"teleported");
    }
    private final class PendingTeleport extends BukkitRunnable {
        final Player player; final Location target,start; final boolean move,damage; int remaining=cfg.getInt("teleport.delay-seconds",3);
        PendingTeleport(Player p,Location t,Location s,boolean m,boolean d){player=p;target=t;start=s;move=m;damage=d;}
        @Override public void run(){
            if(!player.isOnline()){cancel();pending.remove(player.getUniqueId());return;}
            if(move && (player.getWorld()!=start.getWorld() || player.getLocation().distanceSquared(start)>0.01)){cancel();pending.remove(player.getUniqueId());tell(player,"teleport-cancelled");return;}
            if(remaining<=0){finishTeleport(player,target);cancel();return;}
            tell(player,"teleport-countdown","seconds",String.valueOf(remaining)); remaining--;
        }
    }

    @EventHandler public void onMove(PlayerMoveEvent e) {
        PendingTeleport t=pending.get(e.getPlayer().getUniqueId());
        if(t!=null && t.move && e.getTo()!=null && (e.getFrom().getBlockX()!=e.getTo().getBlockX() || e.getFrom().getBlockY()!=e.getTo().getBlockY() || e.getFrom().getBlockZ()!=e.getTo().getBlockZ())) cancelPending(e.getPlayer());
    }
    @EventHandler public void onDamage(EntityDamageEvent e){if(e.getEntity() instanceof Player p){PendingTeleport t=pending.get(p.getUniqueId());if(t!=null && t.damage)cancelPending(p);}}
    @EventHandler public void onQuit(PlayerQuitEvent e){cancelPending(e.getPlayer());}
    private void cancelPending(Player p){PendingTeleport t=pending.remove(p.getUniqueId());if(t!=null){t.cancel();tell(p,"teleport-cancelled");}}

    private void openHomes(Player p,int page) {
        loadHomes(p.getUniqueId(), homes -> {
            List<Home> values=new ArrayList<>(homes.values()); values.sort(Comparator.comparing(h->h.name));
            HomesHolder holder=new HomesHolder(page); Inventory inv=Bukkit.createInventory(holder,54,MM.deserialize(cfg.getString("gui.title","<white>Fun</white><aqua>Homes</aqua> <dark_gray>»</dark_gray>")));
            int start=page*45;
            for(int i=0;i<45 && start+i<values.size();i++){
                Home h=values.get(start+i); Material mat=Material.RED_BED;
                ItemStack item=new ItemStack(mat); ItemMeta meta=item.getItemMeta();
                meta.displayName(MM.deserialize("<aqua>"+escape(h.name)+"</aqua>"));
                List<Component> lore=new ArrayList<>();
                lore.add(MM.deserialize("<gray>World: <white>"+escape(h.world)+"</white>"));
                lore.add(MM.deserialize("<gray>Position: <white>"+(int)h.x+", "+(int)h.y+", "+(int)h.z+"</white>"));
                lore.add(MM.deserialize("<gray>Shared: "+(h.isPublic?"<green>Yes":"<red>No")));
                lore.add(MM.deserialize("<yellow>Left-click: teleport"));
                lore.add(MM.deserialize("<yellow>Right-click: toggle sharing"));
                lore.add(MM.deserialize("<red>Shift + left-click: delete"));
                lore.add(MM.deserialize("<yellow>Shift + right-click: rename"));
                meta.lore(lore); item.setItemMeta(meta); inv.setItem(i,item);
            }
            if(page>0) inv.setItem(45,button(Material.ARROW,"<yellow>Previous page"));
            inv.setItem(49,button(Material.BARRIER,"<red>Close"));
            if(start+45<values.size())inv.setItem(53,button(Material.ARROW,"<yellow>Next page"));
            p.openInventory(inv);
        });
    }
    private ItemStack button(Material m,String name){ItemStack i=new ItemStack(m);ItemMeta x=i.getItemMeta();x.displayName(MM.deserialize(name));i.setItemMeta(x);return i;}
    @EventHandler public void onInventoryClick(InventoryClickEvent e) {
        if(!(e.getView().getTopInventory().getHolder(false) instanceof HomesHolder holder))return;
        e.setCancelled(true); if(!(e.getWhoClicked() instanceof Player p))return;
        int slot=e.getRawSlot(); if(slot<0||slot>=54)return;
        if(slot==49){p.closeInventory();return;}
        if(slot==45){openHomes(p,Math.max(0,holder.page-1));return;}
        if(slot==53){openHomes(p,holder.page+1);return;}
        if(slot>=45)return;
        loadHomes(p.getUniqueId(),homes->{
            List<Home> values=new ArrayList<>(homes.values());values.sort(Comparator.comparing(h->h.name));
            int idx=holder.page*45+slot;if(idx>=values.size())return;
            Home h=values.get(idx);
            if(e.isShiftClick() && e.isRightClick()){
                if(!p.hasPermission("funhomes.delete")){tell(p,"no-permission");return;}
                p.closeInventory(); renamePrompts.put(p.getUniqueId(),h.name); tell(p,"rename-prompt","name",h.name); return;
            }
            if(e.isShiftClick()){
                if(!p.hasPermission("funhomes.delete")){tell(p,"no-permission");return;}
                p.closeInventory(); confirmDelete(p,h.name); return;
            }
            if(e.isRightClick()){
                Home changed=new Home(h.owner,h.name,h.world,h.x,h.y,h.z,h.yaw,h.pitch,!h.isPublic);
                saveHome(changed,ok->{if(ok){homes.put(h.name,changed);tell(p,changed.isPublic?"shared":"unshared");openHomes(p,holder.page);}else tell(p,"database-error");});return;
            }
            p.closeInventory();beginTeleport(p,h);
        });
    }
    @EventHandler public void onRenameChat(AsyncChatEvent e) {
        UUID uuid=e.getPlayer().getUniqueId();
        String oldName=renamePrompts.remove(uuid);
        if(oldName==null)return;
        e.setCancelled(true);
        String input=PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        Bukkit.getScheduler().runTask(this,()->{
            Player player=Bukkit.getPlayer(uuid);
            if(player==null)return;
            if(input.equalsIgnoreCase("cancel")){tell(player,"rename-cancelled");return;}
            String newName=normalize(input);
            if(!validName(newName)){tell(player,"invalid-name");return;}
            rename(player,oldName,newName);
        });
    }

    private void confirmDelete(Player p,String name){
        Inventory inv=Bukkit.createInventory(new ConfirmHolder(name),27,MM.deserialize("<white>Fun</white><aqua>Homes</aqua> <dark_gray>»</dark_gray> <red>Delete?"));
        inv.setItem(11,button(Material.LIME_CONCRETE,"<green>Confirm"));
        inv.setItem(15,button(Material.RED_CONCRETE,"<red>Cancel"));p.openInventory(inv);
    }
    @EventHandler public void onConfirmClick(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder(false) instanceof ConfirmHolder h))return;
        e.setCancelled(true);if(!(e.getWhoClicked() instanceof Player p))return;
        if(e.getRawSlot()==11){p.closeInventory();databaseExecutor.execute(()->{boolean ok=delete(p.getUniqueId(),h.name);Bukkit.getScheduler().runTask(this,()->{if(ok){Map<String,Home> m=cache.get(p.getUniqueId());if(m!=null)m.remove(h.name);tell(p,"deleted","name",h.name);}else tell(p,"database-error");});});}
        else if(e.getRawSlot()==15){p.closeInventory();openHomes(p,0);}
    }
    private static final class HomesHolder implements InventoryHolder {final int page;HomesHolder(int p){page=p;}public Inventory getInventory(){return null;}}
    private static final class ConfirmHolder implements InventoryHolder {final String name;ConfirmHolder(String n){name=n;}public Inventory getInventory(){return null;}}

    private void loadHomes(UUID uuid,Consumer<Map<String,Home>> callback) {
        Map<String,Home> cached=cache.get(uuid); if(cached!=null){callback.accept(cached);return;}
        databaseExecutor.execute(()->{
            Map<String,Home> found=new ConcurrentHashMap<>();
            try(PreparedStatement ps=connection.prepareStatement("SELECT * FROM homes WHERE owner=?")){ps.setString(1,uuid.toString());try(ResultSet rs=ps.executeQuery()){while(rs.next()){Home h=readHome(rs);found.put(h.name,h);}}}
            catch(SQLException ex){getLogger().warning("Load homes failed: "+ex.getMessage());}
            Bukkit.getScheduler().runTask(this,()->{cache.put(uuid,found);callback.accept(found);});
        });
    }
    private Home getHome(UUID owner,String name){
        try(PreparedStatement ps=connection.prepareStatement("SELECT * FROM homes WHERE owner=? AND name=?")){ps.setString(1,owner.toString());ps.setString(2,name);try(ResultSet rs=ps.executeQuery()){return rs.next()?readHome(rs):null;}}
        catch(SQLException e){getLogger().warning("Home lookup failed: "+e.getMessage());return null;}
    }
    private Home readHome(ResultSet r)throws SQLException{return new Home(UUID.fromString(r.getString("owner")),r.getString("name"),r.getString("world"),r.getDouble("x"),r.getDouble("y"),r.getDouble("z"),r.getFloat("yaw"),r.getFloat("pitch"),r.getInt("public")==1);}
    private void saveHome(Home h,Consumer<Boolean> callback){
        databaseExecutor.execute(()->{boolean ok=false;try(PreparedStatement ps=connection.prepareStatement("INSERT INTO homes(owner,name,world,x,y,z,yaw,pitch,public) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(owner,name) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,yaw=excluded.yaw,pitch=excluded.pitch,public=excluded.public")){
            ps.setString(1,h.owner.toString());ps.setString(2,h.name);ps.setString(3,h.world);ps.setDouble(4,h.x);ps.setDouble(5,h.y);ps.setDouble(6,h.z);ps.setFloat(7,h.yaw);ps.setFloat(8,h.pitch);ps.setInt(9,h.isPublic?1:0);ps.executeUpdate();ok=true;
        }catch(SQLException e){getLogger().warning("Save home failed: "+e.getMessage());}boolean result=ok;Bukkit.getScheduler().runTask(this,()->callback.accept(result));});
    }
    private boolean delete(UUID owner,String name){try(PreparedStatement ps=connection.prepareStatement("DELETE FROM homes WHERE owner=? AND name=?")){ps.setString(1,owner.toString());ps.setString(2,name);return ps.executeUpdate()>0;}catch(SQLException e){getLogger().warning("Delete failed: "+e.getMessage());return false;}}
    private int limit(Player p){int limit=cfg.getInt("homes.default-limit",3);for(PermissionAttachmentInfo perm:p.getEffectivePermissions()){String s=perm.getPermission();if(perm.getValue()&&s.startsWith("funhomes.limit.")){try{limit=Math.max(limit,Integer.parseInt(s.substring("funhomes.limit.".length())));}catch(NumberFormatException ignored){}}}return Math.max(0,limit);}
    private boolean worldAllowed(String world){List<String> white=cfg.getStringList("worlds.whitelist"),black=cfg.getStringList("worlds.blacklist");return (white.isEmpty()||white.contains(world))&&!black.contains(world);}
    private String normalize(String s){return s.toLowerCase(Locale.ROOT);}
    private boolean validName(String s){return s.matches("[a-z0-9_-]{1,24}");}
    private String escape(String s){return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");}
    private void tell(CommandSender sender,String key,String... replacements){
        String raw=msg.getString("messages."+key,"<red>Missing message: "+key);
        for(int i=0;i+1<replacements.length;i+=2)raw=raw.replace("{"+replacements[i]+"}",replacements[i+1]);
        sender.sendMessage(MM.deserialize("<white>Fun</white><aqua>Homes</aqua> <dark_gray>»</dark_gray> <white>"+raw+"</white>"));
    }
    @Override public List<String> onTabComplete(CommandSender s,Command c,String a,String[] args){
        if(c.getName().equalsIgnoreCase("home")&&args.length==1)return List.of("default","reload").stream().filter(x->x.startsWith(args[0].toLowerCase())).toList();
        return List.of();
    }
    private record Home(UUID owner,String name,String world,double x,double y,double z,float yaw,float pitch,boolean isPublic){}
}